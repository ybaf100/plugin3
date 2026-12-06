package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * 서버 재시작.
 *   gss restart now     → 바로 재시작 (백업 중이면 백업이 끝나는 대로)
 *   gss restart wait    → 접속자 0명인 상태가 restart.empty-seconds(30초) 이어지면 재시작 (누가 들어오면 다시 셈, 백업 중이면 기다림)
 *                         restart.wait-window(기본 02:00-07:00, 한국시간) 안에서만 셈. 7시가 지나도 못 하면 다음 날 밤으로 넘어감
 *   gss restart cancel  / gss restart (상태)
 *   매일 restart.daily-time(기본 06:00, 한국시간) 고정 재시작: 백업처럼 1분 전·30초 전·10초 전 채팅 알림, 9초부터 카운트다운
 *     (서버가 켜진 지 5분 안이거나 오늘 이미 했으면 안 함, 백업 중이면 끝난 뒤, 카운트다운 중 gss restart cancel 로 오늘만 건너뜀)
 *
 * 플러그인은 서버를 정상 종료(Bukkit.shutdown, 메인 스레드)만 하고, 다시 켜는 것은 바깥에 맡김:
 *   restart.method: systemd       → systemd 서비스의 Restart=always 가 다시 켬 (플러그인은 프로세스·명령어를 실행하지 않음)
 *   restart.method: start-script  → scripts/start.sh 가 .gss-restart 표시를 보고 다시 켬
 *   restart.method: auto          → start.sh(GSS_RESTART_LOOP=1)로 켰으면 start-script, 아니면 막음 (systemd 는 명시적으로 골라야 함)
 *
 * 재시작 의도는 restart-state.yml 에 원자적으로 기록 → 다음 실행 때 한 번만 읽고 지움:
 *   방금(intent-valid-minutes 안) 요청된 재시작이면 디스코드에 "재시작 완료", 오래된 기록이면 무시.
 * 연속 재시작 제한: 5분 안에 max-per-5min 번까지 (systemd StartLimitBurst 에 걸려 서버가 멈추지 않게, force 로 무시)
 */
public final class RestartFeature {

    public static final String FLAG_FILE = ".gss-restart";
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final long WINDOW_MS = 5 * 60 * 1000L;

    private enum Pending { NONE, NOW_AFTER_BACKUP, WAIT_EMPTY }

    private final JavaPlugin plugin;
    private final FileLog log;
    private final File stateFile;
    private final String method;
    private final int emptySeconds;
    private final String kickMessage;
    private final int maxPer5Min;
    private final long intentValidMs;
    /** 예약 재시작을 할 수 있는 시간대 (한국시간). null = 언제든 */
    private final java.time.LocalTime windowStart, windowEnd;
    private static final java.time.ZoneId KST = java.time.ZoneId.of("Asia/Seoul");
    /** 매일 고정 재시작 시각 (null = 끔)과 채팅 알림 */
    private final java.time.LocalTime dailyTime;
    private final int countdownSeconds;
    private final String warnMessage, countMessage;
    private final long bootedAt = System.currentTimeMillis();
    /** 고정 재시작을 이미 한(또는 건너뛴) 날 (restart-state.yml 에 저장 → 다시 켜진 뒤 또 하지 않음) */
    private java.time.LocalDate dailyDone;
    private BukkitTask dailyTask;
    /** 고정 재시작 카운트다운 남은 초 (-1 = 카운트다운 아님) */
    private int dailyLeft = -1;
    private boolean dailyWaitingBackup;
    /** 최근 GSS 재시작 시각 (연속 재시작 제한용, restart-state.yml 에 저장) */
    private final List<Long> history = new ArrayList<>();
    /** 이번 실행이 GSS 재시작으로 켜진 것이면 그 이유 (아니면 null) */
    private final String restartedBy;

    private BukkitTask task;
    private Pending pending = Pending.NONE;
    private int emptyFor;
    private long pendingSince;
    private volatile boolean restarting;

    public RestartFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        this.stateFile = new File(plugin.getDataFolder(), "restart-state.yml");
        var c = plugin.getConfig();
        String m = c.getString("restart.method", "auto").trim().toLowerCase(Locale.ROOT);
        if (!m.equals("systemd") && !m.equals("start-script") && !m.equals("auto")) {
            plugin.getLogger().warning("restart.method 는 auto / systemd / start-script 중 하나여야 합니다: " + m + " → auto");
            m = "auto";
        }
        this.method = m;
        this.emptySeconds = Math.max(1, c.getInt("restart.empty-seconds", 30));
        this.kickMessage = c.getString("restart.kick-message", "&e서버를 재시작합니다. 잠시 뒤 다시 접속해 주세요.");
        this.maxPer5Min = Math.max(1, c.getInt("restart.max-per-5min", 3));
        this.intentValidMs = Math.max(1, c.getLong("restart.intent-valid-minutes", 10)) * 60_000L;
        java.time.LocalTime[] window = parseWindow(c.getString("restart.wait-window", "02:00-07:00"));
        if (window == null) plugin.getLogger().warning("restart.wait-window 형식이 잘못됨 (예: 02:00-07:00, 비우면 언제든): "
                + c.getString("restart.wait-window") + " → 02:00-07:00");
        java.time.LocalTime[] w = window != null ? window : parseWindow("02:00-07:00");
        this.windowStart = w.length == 0 ? null : w[0];
        this.windowEnd = w.length == 0 ? null : w[1];
        String daily = c.getString("restart.daily-time", "06:00");
        java.time.LocalTime dt = null;
        if (daily != null && !daily.isBlank()) {
            try {
                dt = java.time.LocalTime.parse(daily.trim());
            } catch (java.time.format.DateTimeParseException e) {
                plugin.getLogger().warning("restart.daily-time 형식이 잘못됨 (예: 06:00, 비우면 끔): " + daily + " → 고정 재시작 끔");
            }
        }
        this.dailyTime = dt;
        this.countdownSeconds = Math.max(0, c.getInt("restart.countdown-seconds", 60));
        this.warnMessage = c.getString("restart.warn-message", "&c[재시작] &f{seconds}초 후 서버가 재시작됩니다. 잠시 뒤 다시 접속해 주세요.");
        this.countMessage = c.getString("restart.countdown-message", "&c[재시작] &f{seconds}");
        this.restartedBy = consumeIntent();
    }

    /** 매일 고정 재시작 확인 시작 (1초마다, 플러그인이 켜진 뒤) */
    public void start() {
        if (dailyTime == null) return;
        if (effectiveMethod() == null) {
            plugin.getLogger().warning("매일 " + dailyTime + " 고정 재시작이 켜져 있지만 다시 켜 줄 방법이 없어 하지 않습니다 "
                    + "(restart.method: systemd 또는 start.sh, 끄려면 restart.daily-time: \"\")");
            return;
        }
        dailyTask = Bukkit.getScheduler().runTaskTimer(plugin, this::dailyTick, 20L, 20L);
    }

    /** 지금 재시작하느라 꺼지는 중인지 (디스코드 알림을 "꺼짐" 대신 "재시작"으로) */
    public boolean restarting() {
        return restarting;
    }

    /** 이번 실행이 GSS 재시작으로 켜진 것이면 그 이유, 아니면 null */
    public String restartedBy() {
        return restartedBy;
    }

    // ───────────────────────── 예약 시간대 ─────────────────────────

    /** "02:00-07:00" → [시작, 끝], 빈 값 → [] (언제든), 잘못된 형식 → null */
    static java.time.LocalTime[] parseWindow(String raw) {
        if (raw == null || raw.isBlank()) return new java.time.LocalTime[0];
        String[] parts = raw.trim().split("\\s*[-~]\\s*");
        if (parts.length != 2) return null;
        try {
            java.time.LocalTime a = java.time.LocalTime.parse(parts[0]), b = java.time.LocalTime.parse(parts[1]);
            return a.equals(b) ? null : new java.time.LocalTime[]{a, b};
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** 이 시각이 시간대 안인지 (끝 시각은 포함 안 함, 23:00-02:00 처럼 자정을 넘어도 됨) */
    static boolean inWindow(java.time.LocalTime t, java.time.LocalTime start, java.time.LocalTime end) {
        if (start == null) return true;
        return start.isBefore(end) ? !t.isBefore(start) && t.isBefore(end) : !t.isBefore(start) || t.isBefore(end);
    }

    private boolean inWindowNow() {
        return inWindow(java.time.LocalTime.now(KST), windowStart, windowEnd);
    }

    private String windowText() {
        return windowStart == null ? "언제든" : windowStart + "~" + windowEnd + " (한국시간)";
    }

    // ───────────────────────── 방식 ─────────────────────────

    /** start.sh 로 켰는지 */
    static boolean underStartScript() {
        return "1".equals(System.getenv("GSS_RESTART_LOOP"));
    }

    /** systemd 서비스 안에서 돌고 있으면 서비스 이름 (예: minecraft.service), 아니면 null. 읽기만 함 */
    static String systemdUnit() {
        try {
            Path cgroup = Path.of("/proc/self/cgroup");
            if (Files.isReadable(cgroup)) {
                for (String line : Files.readAllLines(cgroup, StandardCharsets.UTF_8)) {
                    // 시스템 서비스만 (user@1000.service 같은 사용자 세션 관리자는 제외)
                    for (String part : line.split("/")) if (part.endsWith(".service") && !part.startsWith("user@")) return part;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // 모름
        }
        return System.getenv("INVOCATION_ID") != null ? "이름 확인 안 됨" : null;
    }

    /** 실제로 쓸 방식: systemd / start-script / null(다시 켜 줄 것이 없음) */
    private String effectiveMethod() {
        return switch (method) {
            case "systemd" -> "systemd";
            case "start-script" -> "start-script";
            default -> underStartScript() ? "start-script" : null;
        };
    }

    private boolean checkMethod(boolean force, Consumer<String> out) {
        String m = effectiveMethod();
        if ("systemd".equals(m)) {
            if (systemdUnit() == null) out.accept("[GSS] 참고: restart.method 가 systemd 인데 systemd 서비스 안에서 실행 중인 것 같지 않습니다. "
                    + "서비스에 Restart=always 가 없으면 꺼지기만 합니다.");
            return true;
        }
        if ("start-script".equals(m)) {
            if (underStartScript() || force) return true;
            out.accept("[GSS] restart.method 가 start-script 인데 start.sh 로 켜지 않았습니다 (꺼지기만 함). 강제로 하려면 force.");
            return false;
        }
        if (force) return true;
        String unit = systemdUnit();
        out.accept("[GSS] 서버를 다시 켜 줄 방법이 정해지지 않아 재시작하면 꺼지기만 합니다 (restart.method: auto).");
        if (unit != null) {
            out.accept("  systemd 서비스(" + unit + ")로 실행 중입니다. 서비스에 Restart=always 가 있으면 config.yml 에 restart.method: systemd 로 바꾸고 서버를 한 번 재시작하세요.");
        } else {
            out.accept("  systemd(Restart=always)로 운영하면 restart.method: systemd, 아니면 scripts/start.sh 로 켜세요. 강제로 하려면 force.");
        }
        return false;
    }

    // ───────────────────────── 명령어 ─────────────────────────

    public void command(String[] args, Consumer<String> out) {
        String sub = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        boolean force = args.length >= 3 && args[2].equalsIgnoreCase("force");
        if ((sub.equals("now") || sub.equals("wait")) && restarting) {
            out.accept("[GSS] 이미 재시작하는 중입니다.");
            return;
        }
        switch (sub) {
            case "now" -> {
                if (!checkMethod(force, out) || !checkLimit(force, out)) return;
                if (backupRunning()) {
                    startPending(Pending.NOW_AFTER_BACKUP);
                    out.accept("[GSS] 지금 백업 중입니다. 백업이 끝나는 대로 재시작합니다 (취소: gss restart cancel).");
                    log.write("시스템/재시작.log", FileLog.line("바로 재시작 요청 → 백업 끝날 때까지 연기"));
                    return;
                }
                cancelPending();
                restart("바로 재시작 (gss restart now)", out);
            }
            case "wait" -> {
                if (!checkMethod(force, out) || !checkLimit(force, out)) return;
                if (pending != Pending.NONE) {
                    out.accept("[GSS] 이미 재시작을 예약해 두었습니다. " + pendingStatus());
                    return;
                }
                startPending(Pending.WAIT_EMPTY);
                int online = Bukkit.getOnlinePlayers().size();
                boolean now = inWindowNow();
                out.accept("[GSS] 재시작 예약: " + windowText() + " 사이에 접속자 0명이 " + emptySeconds + "초 이어지면 재시작합니다 (지금 "
                        + online + "명" + (!now ? ", 시간대 밖이라 " + windowStart + "부터 셈" : online == 0 ? ", " + emptySeconds + "초 뒤 재시작" : "")
                        + "). 취소: gss restart cancel");
                log.write("시스템/재시작.log", FileLog.line("재시작 예약 (" + windowText() + ", 접속자 0명 " + emptySeconds + "초 유지 시)"));
            }
            case "cancel" -> {
                if (dailyLeft >= 0 || dailyWaitingBackup) {
                    dailyLeft = -1;
                    dailyWaitingBackup = false;
                    Bukkit.getServer().broadcast(LEGACY.deserialize("&c[재시작] &f서버 재시작이 취소되었습니다."));
                    out.accept("[GSS] 오늘 " + dailyTime + " 고정 재시작을 취소했습니다 (내일은 다시 함).");
                    log.write("시스템/재시작.log", FileLog.line("오늘 고정 재시작 취소"));
                    if (pending == Pending.NONE) return;
                }
                if (pending == Pending.NONE) out.accept("[GSS] 예약된 재시작이 없습니다.");
                else {
                    cancelPending();
                    out.accept("[GSS] 재시작 예약을 취소했습니다.");
                    log.write("시스템/재시작.log", FileLog.line("재시작 예약 취소"));
                }
            }
            default -> status().forEach(out);
        }
    }

    public List<String> status() {
        String m = effectiveMethod();
        String unit = systemdUnit();
        List<String> out = new ArrayList<>();
        out.add("[GSS] 재시작: " + (restarting ? "재시작하는 중" : pending == Pending.NONE ? "예약 없음" : "예약됨 · " + pendingStatus()));
        out.add("  방식: restart.method=" + method + " → " + (m == null ? "다시 켜 줄 것 없음 (재시작 명령 막힘)"
                : m.equals("systemd") ? "systemd 가 다시 켬" : "start.sh 가 다시 켬"));
        out.add("  systemd 서비스: " + (unit == null ? "아님" : unit) + " · start.sh: " + (underStartScript() ? "사용 중" : "아님"));
        out.add("  최근 5분 GSS 재시작 " + recentCount() + "/" + maxPer5Min + "번"
                + (restartedBy != null ? " · 이번 실행은 GSS 재시작으로 켜짐 (" + restartedBy + ")" : ""));
        out.add("  매일 고정 재시작: " + (dailyTime == null ? "끔 (restart.daily-time)" : dailyTime + " (한국시간)"
                + (dailyTask == null ? " · 다시 켜 줄 방법이 없어 안 함" : dailyLeft >= 0 ? " · " + dailyLeft + "초 뒤"
                : dailyWaitingBackup ? " · 백업 끝나길 기다리는 중" : java.time.LocalDate.now(KST).equals(dailyDone) ? " · 오늘은 함" : "")));
        out.add("  gss restart now (바로) · wait (" + windowText() + " 사이 접속자 0명 " + emptySeconds + "초 유지되면) · cancel (예약 취소)");
        return out;
    }

    private String pendingStatus() {
        long minutes = (System.currentTimeMillis() - pendingSince) / 60000;
        if (pending == Pending.NOW_AFTER_BACKUP) return minutes + "분째 백업이 끝나길 기다리는 중 (끝나면 바로 재시작)";
        int online = Bukkit.getOnlinePlayers().size();
        return minutes + "분째 기다리는 중, 지금 " + online + "명"
                + (!inWindowNow() ? ", 시간대(" + windowText() + ") 밖이라 " + windowStart + "까지 기다림"
                : backupRunning() ? ", 백업 중이라 기다림" : online == 0 ? " (" + emptyFor + "/" + emptySeconds + "초)" : "");
    }

    private boolean checkLimit(boolean force, Consumer<String> out) {
        if (force || recentCount() < maxPer5Min) return true;
        out.accept("[GSS] 최근 5분 동안 이미 " + recentCount() + "번 재시작했습니다 (restart.max-per-5min: " + maxPer5Min
                + "). 너무 자주 재시작하면 systemd 가 서버를 다시 켜지 않을 수 있어 막았습니다. 정말 하려면 force.");
        return false;
    }

    private int recentCount() {
        long now = System.currentTimeMillis();
        return (int) history.stream().filter(t -> now - t < WINDOW_MS).count();
    }

    private static boolean backupRunning() {
        BackupFeature backup = BackupFeature.current();
        return backup != null && backup.running();
    }

    // ───────────────────────── 대기 ─────────────────────────

    private void startPending(Pending p) {
        cancelPending();
        pending = p;
        pendingSince = System.currentTimeMillis();
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    /** 1초마다. NOW_AFTER_BACKUP: 백업이 끝나면 재시작. WAIT_EMPTY: 접속자 0명이면 셈, 누가 있거나 백업 중이면 처음부터 */
    private void tick() {
        if (pending == Pending.NOW_AFTER_BACKUP) {
            if (backupRunning()) return;
            cancelPending();
            restart("바로 재시작 (백업이 끝난 뒤)", this::console);
            return;
        }
        if (!inWindowNow()) { // 시간대 밖: 세지 않음 (끝 시각이 지나면 다음 날 시작 시각까지)
            if (emptyFor > 0) console("재시작 예약: 시간대(" + windowText() + ")가 끝나 " + windowStart + "까지 기다립니다");
            emptyFor = 0;
            return;
        }
        int online = Bukkit.getOnlinePlayers().size();
        if (online > 0 || backupRunning()) {
            if (emptyFor > 0) console("재시작 예약: " + (online > 0 ? "접속자가 생겨" : "백업 중이라") + " 다시 기다립니다");
            emptyFor = 0;
            return;
        }
        if (emptyFor == 0) console("재시작 예약: 접속자 0명 → " + emptySeconds + "초 이어지면 재시작");
        if (++emptyFor >= emptySeconds) {
            cancelPending();
            restart("예약 재시작 (접속자 0명 " + emptySeconds + "초)", this::console);
        }
    }

    /** 1초마다: 고정 시각 countdown 초 전에 카운트다운 시작 → 0초에 재시작 */
    private void dailyTick() {
        if (restarting) return;
        if (dailyWaitingBackup) {
            if (backupRunning()) return;
            dailyWaitingBackup = false;
            restart("매일 " + dailyTime + " 고정 재시작 (백업이 끝난 뒤)", this::console);
            return;
        }
        if (dailyLeft >= 0) {
            int sec = dailyLeft--;
            if (sec <= 0) {
                dailyLeft = -1;
                if (backupRunning()) {
                    dailyWaitingBackup = true;
                    console("고정 재시작: 백업 중이라 끝난 뒤 재시작합니다");
                    return;
                }
                restart("매일 " + dailyTime + " 고정 재시작", this::console);
            } else if (sec < 10) {
                broadcast(countMessage, sec);
            } else if (sec == 60 || sec == 30 || sec == 10) {
                broadcast(warnMessage, sec);
            }
            return;
        }
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(KST);
        java.time.LocalDate today = now.toLocalDate();
        if (today.equals(dailyDone)) return;
        java.time.ZonedDateTime at = today.atTime(dailyTime).atZone(KST);
        long until = java.time.Duration.between(now, at).getSeconds();
        if (until > countdownSeconds || until < -120) return; // 정한 시각 countdown 초 전 ~ 2분 뒤 사이에만
        dailyDone = today;
        saveDailyDone();
        if (System.currentTimeMillis() - bootedAt < 5 * 60_000L) {
            console("고정 재시작: 서버가 켜진 지 5분이 안 돼 오늘은 건너뜁니다");
            log.write("시스템/재시작.log", FileLog.line("고정 재시작 건너뜀 (켜진 지 5분 안)"));
            return;
        }
        if (recentCount() >= maxPer5Min) {
            console("고정 재시작: 최근 5분 동안 재시작이 많아 오늘은 건너뜁니다");
            log.write("시스템/재시작.log", FileLog.line("고정 재시작 건너뜀 (최근 재시작 많음)"));
            return;
        }
        dailyLeft = (int) Math.max(0, until);
        console("고정 재시작: " + dailyLeft + "초 뒤 재시작합니다 (채팅으로 알림 중, 취소: gss restart cancel)");
        if (dailyLeft >= 10) broadcast(warnMessage, dailyLeft); // 시작 알림 (60·30·10초는 아래에서)
        if (dailyLeft == 60 || dailyLeft == 30 || dailyLeft == 10) dailyLeft--; // 같은 알림을 두 번 보내지 않게
    }

    private void broadcast(String text, int seconds) {
        if (text == null || text.isBlank()) return;
        Bukkit.getServer().broadcast(LEGACY.deserialize(text.replace("{seconds}", String.valueOf(seconds))));
    }

    private void console(String message) {
        plugin.getLogger().info(message.replace("[GSS] ", ""));
    }

    private void cancelPending() {
        if (task != null) task.cancel();
        task = null;
        pending = Pending.NONE;
        emptyFor = 0;
    }

    // ───────────────────────── 재시작 ─────────────────────────

    /** 메인 스레드에서: 재시작 의도 기록 → 접속자 내보냄 → 서버 정상 종료 (다시 켜는 것은 systemd / start.sh) */
    private void restart(String why, Consumer<String> out) {
        if (restarting) return;
        String m = effectiveMethod();
        long now = System.currentTimeMillis();
        try {
            if ("start-script".equals(m)) {
                Files.writeString(Path.of(FLAG_FILE), why + "\n");
            }
            history.removeIf(t -> now - t >= WINDOW_MS);
            history.add(now);
            writeState(now, why, m == null ? "force" : m);
        } catch (IOException e) {
            history.remove(Long.valueOf(now));
            out.accept("[GSS] 재시작 기록을 저장하지 못해 재시작을 멈췄습니다: " + e.getMessage());
            return;
        }
        restarting = true;
        log.write("시스템/재시작.log", FileLog.line(why + " (방식: " + (m == null ? "force" : m) + ")"));
        out.accept("[GSS] 서버를 재시작합니다: " + why);
        var message = LEGACY.deserialize(kickMessage);
        for (Player p : Bukkit.getOnlinePlayers()) p.kick(message);
        Bukkit.shutdown();
    }

    public void shutdown() {
        cancelPending();
        if (dailyTask != null) dailyTask.cancel();
    }

    // ───────────────────────── restart-state.yml ─────────────────────────

    /** 재시작 의도와 최근 재시작 시각을 임시 파일에 쓴 뒤 바꿔 끼움 (쓰다가 꺼져도 반쪽짜리 파일이 남지 않게) */
    private void writeState(long requestedAt, String reason, String how) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("gss restart 기록 (플러그인이 관리). pending 은 다음 실행 때 한 번 읽고 지움."));
        if (requestedAt > 0) {
            yaml.set("pending.requested-at", requestedAt);
            yaml.set("pending.reason", reason);
            yaml.set("pending.method", how);
        }
        yaml.set("history", new ArrayList<>(history));
        if (dailyDone != null) yaml.set("daily-done", dailyDone.toString());
        Path target = stateFile.toPath();
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(stateFile.getName() + ".tmp");
        Files.writeString(tmp, yaml.saveToString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void saveDailyDone() {
        try {
            writeState(0, null, null);
        } catch (IOException e) {
            plugin.getLogger().warning("restart-state.yml 저장 실패: " + e.getMessage());
        }
    }

    /** 켜질 때 한 번: 지난번 재시작 의도를 읽고 지움. 방금 요청된 것이면 그 이유, 오래됐거나 없으면 null */
    private String consumeIntent() {
        if (!stateFile.exists()) return null;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(stateFile);
        long now = System.currentTimeMillis();
        try {
            String d = yaml.getString("daily-done", "");
            if (!d.isEmpty()) dailyDone = java.time.LocalDate.parse(d);
        } catch (java.time.format.DateTimeParseException ignored) {
            // 없음
        }
        for (Object o : yaml.getList("history", List.of())) {
            if (o instanceof Number n && now - n.longValue() < WINDOW_MS && n.longValue() <= now) history.add(n.longValue());
        }
        String result = null;
        long at = yaml.getLong("pending.requested-at", 0);
        if (at > 0) {
            String reason = yaml.getString("pending.reason", "gss restart");
            long age = now - at;
            if (age >= 0 && age < intentValidMs) {
                result = reason;
                plugin.getLogger().info("GSS 재시작으로 다시 켜졌습니다 (" + reason + ", " + age / 1000 + "초 전 요청)");
                log.write("시스템/재시작.log", FileLog.line("다시 켜짐 (" + reason + ", " + age / 1000 + "초 걸림)"));
            } else {
                plugin.getLogger().info("오래된 재시작 기록은 무시합니다 (" + reason + ", " + Math.max(0, age) / 60000 + "분 전)");
                log.write("시스템/재시작.log", FileLog.line("오래된 재시작 기록 무시 (" + reason + ")"));
            }
        }
        try {
            writeState(0, null, null); // pending 지움 (history 만 남김) → 다음 실행 때 다시 처리하지 않음
        } catch (IOException e) {
            plugin.getLogger().warning("restart-state.yml 정리 실패: " + e.getMessage());
            if (!stateFile.delete()) plugin.getLogger().warning("restart-state.yml 을 지우지도 못했습니다. 다음 실행 때 재시작 완료 알림이 또 갈 수 있습니다.");
        }
        return result;
    }
}
