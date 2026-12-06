package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 자동 백업: 매일 정한 시각(기본 23:50, 일차가 바뀌기 전)에 월드 폴더 전부와 plugins/GroupSurvivalSystem 을 복사.
 * - 서버 폴더의 backups/yyyy-MM-dd_HH-mm_auto/ 에 그대로 복사 (압축 안 함: 지역 파일은 이미 압축돼 있고 CPU 를 아낌, 되돌릴 때 그대로 복사)
 * - 시작 전에 플레이어·월드를 저장하고, 복사하는 동안만 자동 저장을 멈춤 (청크 언로드 저장은 계속되므로 실제 월드는 잃는 것 없음)
 * - 복사는 따로 스레드(낮은 우선순위)에서 → 메인 스레드는 저장하는 순간만 씀
 * - keep 개보다 많으면 오래된 것부터 지움. 디스크 남은 공간이 min-free-gb 보다 적으면 건너뜀
 * - 시작 전에 채팅으로 알림: 1분 전, 30초 전, 10초 전부터 카운트다운 (countdown-seconds, 자동 백업은 그만큼 일찍 시작해 정한 시각에 백업)
 * - 콘솔 gss backup (상태) / gss backup now (카운트다운 뒤 백업) / gss backup now 0 (바로)
 */
public final class BackupFeature {

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm");

    private static volatile BackupFeature current;

    private final JavaPlugin plugin;
    private final FileLog log;
    private final boolean enabled;
    private final LocalTime time;
    private final int keep;
    private final Path folder;
    private final long minFreeBytes;
    private final int countdownSeconds;
    private final String warnMessage, countMessage, startMessage;
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private volatile boolean running;
    private volatile String last = "아직 없음";
    private final Map<World, Boolean> autoSaveBefore = new LinkedHashMap<>();
    private int taskId = -1;
    /** 오늘 자동 백업을 이미 했는지 (보관 개수가 적어 오늘 것이 지워져도 다시 하지 않게) */
    private java.time.LocalDate lastAutoDay;

    public BackupFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        var c = plugin.getConfig();
        this.enabled = c.getBoolean("backup.enabled", true);
        LocalTime parsed;
        try {
            parsed = LocalTime.parse(c.getString("backup.time", "23:50").trim());
        } catch (RuntimeException e) {
            plugin.getLogger().warning("backup.time 형식이 잘못됨 (예: 23:50): " + c.getString("backup.time") + " → 23:50 으로 함");
            parsed = LocalTime.of(23, 50);
        }
        this.time = parsed;
        this.keep = Math.max(1, c.getInt("backup.keep", 5));
        Path root = plugin.getServer().getWorldContainer().toPath().toAbsolutePath().normalize();
        this.folder = root.resolve(c.getString("backup.folder", "backups")).normalize();
        this.minFreeBytes = Math.max(0, (long) (c.getDouble("backup.min-free-gb", 5) * (1L << 30)));
        this.countdownSeconds = Math.max(0, c.getInt("backup.countdown-seconds", 60));
        this.warnMessage = c.getString("backup.warn-message", "&e[백업] &f{seconds}초 후 서버 백업이 진행됩니다. 잠깐 끊길 수 있습니다.");
        this.countMessage = c.getString("backup.countdown-message", "&e[백업] &f{seconds}");
        this.startMessage = c.getString("backup.start-message", "&e[백업] &f백업을 시작합니다.");
    }

    /** 지금 백업 중인지 (카운트다운 포함) */
    public boolean running() {
        return running;
    }

    public int countdownSeconds() {
        return countdownSeconds;
    }

    public static BackupFeature current() {
        return current;
    }

    public void start() {
        current = this;
        if (!enabled) return;
        // 30초마다 시각 확인 (정한 시각부터 10분 안, 오늘 자동 백업이 아직 없으면)
        taskId = Bukkit.getScheduler().runTaskTimer(plugin, this::checkTime, 20L * 30, 20L * 30).getTaskId();
    }

    public void shutdown() {
        if (taskId != -1) Bukkit.getScheduler().cancelTask(taskId);
        if (countdownTask != -1) Bukkit.getScheduler().cancelTask(countdownTask);
        restoreAutoSave(); // 백업 도중 꺼지면 (서버 종료 때는 어차피 전부 저장됨)
        if (current == this) current = null;
    }

    private void checkTime() {
        // 카운트다운이 끝나는 시각 기준으로 판단 (23:50 백업이면 23:49 쯤 카운트다운 시작)
        ZonedDateTime now = ZonedDateTime.now(KOREA).plusSeconds(countdownSeconds);
        LocalTime t = now.toLocalTime();
        if (t.isBefore(time) || t.isAfter(time.plusMinutes(10)) || running) return;
        if (now.toLocalDate().equals(lastAutoDay)) return;
        String today = now.toLocalDate().toString();
        try (Stream<Path> list = Files.exists(folder) ? Files.list(folder) : Stream.empty()) {
            if (list.anyMatch(p -> p.getFileName().toString().startsWith(today) && p.getFileName().toString().endsWith("_auto"))) return;
        } catch (IOException ignored) {
        }
        lastAutoDay = now.toLocalDate();
        run("auto", countdownSeconds, plugin.getLogger()::info);
    }

    private int countdownTask = -1;

    /** 백업 (메인 스레드에서 부름). kind = auto / manual, countdown 초 동안 채팅으로 알린 뒤 시작 */
    public void run(String kind, int countdown, Consumer<String> out) {
        if (running) {
            out.accept("[GSS] 이미 백업 중입니다.");
            return;
        }
        try {
            Files.createDirectories(folder);
            long free = Files.getFileStore(folder).getUsableSpace();
            if (free < minFreeBytes) {
                String why = "디스크 남은 공간이 " + gb(free) + " 라서 백업을 건너뜁니다 (backup.min-free-gb). 오래된 백업을 지우세요: " + folder;
                plugin.getLogger().warning("[백업] " + why);
                log.write("시스템/백업.log", FileLog.line("건너뜀: " + why));
                out.accept("[GSS] " + why);
                last = "건너뜀 (공간 부족) " + ZonedDateTime.now(KOREA).format(NAME);
                return;
            }
        } catch (IOException e) {
            out.accept("[GSS] 백업 폴더를 만들 수 없습니다: " + folder + " (" + e.getMessage() + ")");
            return;
        }
        running = true;
        if (countdown <= 0) {
            begin(kind, out);
            return;
        }
        out.accept("[GSS] " + countdown + "초 뒤 백업합니다 (채팅으로 알림 중)");
        int[] left = {countdown};
        countdownTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            int s = left[0]--;
            if (s <= 0) {
                Bukkit.getScheduler().cancelTask(countdownTask);
                countdownTask = -1;
                broadcast(startMessage, 0);
                begin(kind, out);
            } else if (s < 10) {
                broadcast(countMessage, s);
            } else if (s == countdown || s == 60 || s == 30 || s == 10) {
                broadcast(warnMessage, s);
            }
        }, 0L, 20L).getTaskId();
    }

    private void broadcast(String text, int seconds) {
        if (text == null || text.isBlank()) return;
        Bukkit.getServer().broadcast(LEGACY.deserialize(text.replace("{seconds}", String.valueOf(seconds))));
    }

    /** 저장하고 복사 시작 */
    private void begin(String kind, Consumer<String> out) {
        long t0 = System.currentTimeMillis();
        // 1) 지금 상태를 디스크에 저장, 복사하는 동안 자동 저장 멈춤
        Bukkit.savePlayers();
        List<Path> sources = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            world.save();
            autoSaveBefore.put(world, world.isAutoSave());
            world.setAutoSave(false);
            sources.add(levelRoot(world.getWorldFolder().toPath().toAbsolutePath().normalize()));
        }
        sources.add(plugin.getDataFolder().toPath().toAbsolutePath().normalize());
        // 26.x 는 네더·엔드가 world 폴더 안에 있음 → 같은 폴더·다른 폴더 안에 든 것은 빼서 두 번 복사하지 않음
        List<Path> unique = new ArrayList<>();
        for (Path p : sources) {
            if (unique.contains(p)) continue;
            if (sources.stream().anyMatch(o -> !o.equals(p) && p.startsWith(o))) continue;
            unique.add(p);
        }
        sources.clear();
        sources.addAll(unique);
        long saveMs = System.currentTimeMillis() - t0;
        Path target = folder.resolve(ZonedDateTime.now(KOREA).format(NAME) + "_" + kind);
        out.accept("[GSS] 백업 시작 → " + target + " (저장 " + saveMs + "ms, 복사는 따로 스레드)");

        Thread thread = new Thread(() -> {
            long[] stat = new long[3]; // 파일 수, 바이트, 실패
            String error = null;
            try {
                for (Path src : sources) {
                    if (target.startsWith(src)) continue; // 백업 폴더를 그 안에 둔 경우
                    copy(src, target.resolve(src.getFileName().toString()), stat);
                }
            } catch (IOException | RuntimeException e) {
                error = e.toString();
            }
            String err = error;
            long ms = System.currentTimeMillis() - t0;
            Bukkit.getScheduler().runTask(plugin, () -> finish(target, stat, err, ms, out));
        }, "GSS-Backup");
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.setDaemon(true);
        thread.start();
    }

    private void finish(Path target, long[] stat, String error, long ms, Consumer<String> out) {
        restoreAutoSave();
        running = false;
        String when = ZonedDateTime.now(KOREA).format(NAME);
        if (error != null) {
            String text = "백업 실패: " + error + " (" + target + ")";
            plugin.getLogger().warning("[백업] " + text);
            log.write("시스템/백업.log", FileLog.line(text));
            out.accept("[GSS] " + text);
            last = "실패 " + when + " (" + error + ")";
            return;
        }
        List<String> removed = prune();
        String text = "백업 완료: " + target.getFileName() + " · 파일 " + stat[0] + "개 · " + gb(stat[1]) + " · " + Math.round(ms / 1000.0) + "초"
                + (stat[2] > 0 ? " · 복사 못 한 파일 " + stat[2] + "개 (쓰는 중이던 파일, 로그 참고)" : "")
                + (removed.isEmpty() ? "" : " · 오래된 백업 지움: " + String.join(", ", removed));
        plugin.getLogger().info("[백업] " + text);
        log.write("시스템/백업.log", FileLog.line(text));
        out.accept("[GSS] " + text);
        last = text;
    }

    private void restoreAutoSave() {
        for (var e : autoSaveBefore.entrySet()) {
            try {
                e.getKey().setAutoSave(e.getValue());
            } catch (RuntimeException ignored) {
            }
        }
        autoSaveBefore.clear();
    }

    private void copy(Path src, Path dst, long[] stat) throws IOException {
        if (!Files.exists(src)) return;
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(folder)) return FileVisitResult.SKIP_SUBTREE;
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString();
                if (name.equals("session.lock")) return FileVisitResult.CONTINUE;
                try {
                    Files.copy(file, dst.resolve(src.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES);
                    stat[0]++;
                    stat[1] += attrs.size();
                } catch (IOException e) {
                    stat[2]++;
                    log.write("시스템/백업.log", FileLog.line("복사 실패 " + file + ": " + e.getMessage()));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                stat[2]++;
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 월드 저장 폴더 전체 (level.dat 이 있는 폴더). 26.x 는 world/dimensions/minecraft/overworld 처럼 차원 폴더가
     * world 안에 있고 level.dat·플레이어 데이터(players/)는 world 에 있으므로, 차원 폴더만 복사하면 안 됨
     */
    private Path levelRoot(Path dimension) {
        Path container = plugin.getServer().getWorldContainer().toPath().toAbsolutePath().normalize();
        for (Path p = dimension; p != null && p.startsWith(container) && !p.equals(container); p = p.getParent()) {
            if (Files.exists(p.resolve("level.dat"))) return p;
        }
        return dimension;
    }

    /** keep 개만 남기고 오래된 백업 폴더 삭제 (이름이 날짜순) */
    private List<String> prune() {
        List<String> removed = new ArrayList<>();
        List<Path> all = backups();
        for (int i = 0; i < all.size() - keep; i++) {
            Path old = all.get(i);
            try (Stream<Path> walk = Files.walk(old)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException ignored) {
                    }
                });
                removed.add(old.getFileName().toString());
            } catch (IOException e) {
                plugin.getLogger().warning("[백업] 오래된 백업을 지우지 못했습니다: " + old + " (" + e.getMessage() + ")");
            }
        }
        return removed;
    }

    private List<Path> backups() {
        if (!Files.isDirectory(folder)) return List.of();
        try (Stream<Path> list = Files.list(folder)) {
            return list.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}_(auto|manual)"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("[GSS] 자동 백업: " + (enabled ? "켜짐, 매일 " + time + " (한국시간)" : "꺼짐 (backup.enabled)") + " · " + keep + "개 보관 · " + folder);
        try {
            Files.createDirectories(folder);
            out.add("[GSS] 디스크 남은 공간: " + gb(Files.getFileStore(folder).getUsableSpace()) + " (이보다 적으면 건너뜀: " + gb(minFreeBytes) + ")");
        } catch (IOException ignored) {
        }
        out.add("[GSS] " + (running ? "지금 백업 중" : "마지막: " + last));
        List<Path> all = backups();
        out.add("[GSS] 보관 중인 백업 " + all.size() + "개" + (all.isEmpty() ? "" : ": " + String.join(", ", all.stream().map(p -> p.getFileName().toString()).toList())));
        return out;
    }

    private static String gb(long bytes) {
        return String.format("%.1f GB", bytes / (double) (1L << 30));
    }
}
