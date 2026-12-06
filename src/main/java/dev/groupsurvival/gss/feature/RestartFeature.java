package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * 서버 재시작.
 *   gss restart now   → 바로 재시작
 *   gss restart wait  → 접속자가 0명인 상태가 restart.empty-seconds(30초) 이어지면 재시작 (누가 들어오면 다시 셈)
 *   gss restart cancel / gss restart (상태)
 *
 * 재시작 = 서버 폴더에 .gss-restart 표시 파일을 만들고 서버를 끔 → 시작 스크립트(start.sh)가 그 파일을 보고 다시 켬.
 * start.sh 는 GSS_RESTART_LOOP=1 을 넣고 서버를 켜므로, 이게 없으면(그냥 java 로 켰으면) 꺼지기만 하니 막음 (force 로 무시).
 */
public final class RestartFeature {

    public static final String FLAG_FILE = ".gss-restart";
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final JavaPlugin plugin;
    private final FileLog log;
    private final int emptySeconds;
    private final String kickMessage;
    private BukkitTask waitTask;
    private int emptyFor;
    private long waitingSince;
    private volatile boolean restarting;

    public RestartFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        var c = plugin.getConfig();
        this.emptySeconds = Math.max(1, c.getInt("restart.empty-seconds", 30));
        this.kickMessage = c.getString("restart.kick-message", "&e서버를 재시작합니다. 잠시 뒤 다시 접속해 주세요.");
    }

    /** 지금 재시작하느라 꺼지는 중인지 (디스코드 알림을 "꺼짐" 대신 "재시작"으로) */
    public boolean restarting() {
        return restarting;
    }

    /** start.sh 로 켰는지 (꺼진 뒤 다시 켜 주는 것이 있는지) */
    static boolean underStartScript() {
        return "1".equals(System.getenv("GSS_RESTART_LOOP"));
    }

    public void command(String[] args, Consumer<String> out) {
        String sub = args.length >= 2 ? args[1].toLowerCase(java.util.Locale.ROOT) : "";
        boolean force = args.length >= 3 && args[2].equalsIgnoreCase("force");
        switch (sub) {
            case "now" -> {
                if (!checkScript(force, out)) return;
                BackupFeature backup = BackupFeature.current();
                if (backup != null && backup.running()) {
                    out.accept("[GSS] 지금 백업 중이라 재시작할 수 없습니다. 끝난 뒤 다시 하거나 gss restart wait 로 예약하세요.");
                    return;
                }
                cancelWait();
                restart("바로 재시작 (gss restart now)", out);
            }
            case "wait" -> {
                if (!checkScript(force, out)) return;
                if (waitTask != null) {
                    out.accept("[GSS] 이미 재시작을 예약해 두었습니다. " + waitStatus());
                    return;
                }
                emptyFor = 0;
                waitingSince = System.currentTimeMillis();
                waitTask = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
                int online = Bukkit.getOnlinePlayers().size();
                out.accept("[GSS] 재시작 예약: 접속자 0명이 " + emptySeconds + "초 이어지면 재시작합니다 (지금 " + online + "명"
                        + (online == 0 ? ", " + emptySeconds + "초 뒤 재시작" : "") + "). 취소: gss restart cancel");
                log.write("시스템/재시작.log", FileLog.line("재시작 예약 (접속자 0명 " + emptySeconds + "초 유지 시)"));
            }
            case "cancel" -> {
                if (waitTask == null) out.accept("[GSS] 예약된 재시작이 없습니다.");
                else {
                    cancelWait();
                    out.accept("[GSS] 재시작 예약을 취소했습니다.");
                    log.write("시스템/재시작.log", FileLog.line("재시작 예약 취소"));
                }
            }
            default -> status().forEach(out);
        }
    }

    public List<String> status() {
        return List.of(
                "[GSS] 재시작: " + (waitTask == null ? "예약 없음" : "예약됨 · " + waitStatus()),
                "  시작 스크립트(start.sh): " + (underStartScript() ? "사용 중 → 꺼지면 다시 켜짐" : "아님 → 재시작하면 꺼지기만 함 (서버운영가이드 참고)"),
                "  gss restart now (바로) · wait (접속자 0명 " + emptySeconds + "초 유지되면) · cancel (예약 취소)");
    }

    private String waitStatus() {
        long minutes = (System.currentTimeMillis() - waitingSince) / 60000;
        int online = Bukkit.getOnlinePlayers().size();
        return minutes + "분째 기다리는 중, 지금 " + online + "명" + (online == 0 ? " (" + emptyFor + "/" + emptySeconds + "초)" : "");
    }

    private boolean checkScript(boolean force, Consumer<String> out) {
        if (underStartScript() || force) return true;
        out.accept("[GSS] 서버를 start.sh(다시 켜 주는 시작 스크립트)로 켜지 않아서, 재시작하면 꺼지기만 하고 다시 켜지지 않습니다.");
        out.accept("  서버운영가이드의 start.sh 로 서버를 켜 주세요. systemd 등 다른 방법으로 다시 켜지게 해 뒀다면: gss restart "
                + "<now|wait> force");
        return false;
    }

    /** 1초마다: 접속자 0명이면 셈, 누가 있으면 처음부터. 백업 중에는 기다림 */
    private void tick() {
        int online = Bukkit.getOnlinePlayers().size();
        BackupFeature backup = BackupFeature.current();
        if (online > 0 || (backup != null && backup.running())) {
            if (emptyFor > 0) plugin.getLogger().info("재시작 예약: 접속자가 생겨 다시 기다립니다");
            emptyFor = 0;
            return;
        }
        if (emptyFor == 0) plugin.getLogger().info("재시작 예약: 접속자 0명 → " + emptySeconds + "초 이어지면 재시작");
        if (++emptyFor >= emptySeconds) {
            cancelWait();
            restart("예약 재시작 (접속자 0명 " + emptySeconds + "초)", m -> plugin.getLogger().info(m.replace("[GSS] ", "")));
        }
    }

    private void cancelWait() {
        if (waitTask != null) waitTask.cancel();
        waitTask = null;
        emptyFor = 0;
    }

    private void restart(String why, Consumer<String> out) {
        try {
            Files.writeString(Path.of(FLAG_FILE), why + "\n");
        } catch (IOException e) {
            out.accept("[GSS] 재시작 표시 파일(" + FLAG_FILE + ")을 만들지 못해 재시작을 멈췄습니다: " + e.getMessage());
            return;
        }
        restarting = true;
        log.write("시스템/재시작.log", FileLog.line(why));
        out.accept("[GSS] 서버를 재시작합니다: " + why);
        var message = LEGACY.deserialize(kickMessage);
        for (Player p : Bukkit.getOnlinePlayers()) p.kick(message);
        Bukkit.shutdown();
    }

    public void shutdown() {
        cancelWait();
    }
}
