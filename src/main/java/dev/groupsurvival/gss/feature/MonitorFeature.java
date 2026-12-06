package dev.groupsurvival.gss.feature;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 휴대폰 감시 앱(GSS 모니터)용 상태 주소.
 *
 * GET /status  (헤더 Authorization: Bearer <monitor.token>) → 서버 자원 JSON
 * - 보내는 것: TPS, MSPT, 메인 스레드 멈춤 여부, JVM 힙 RAM, 시스템 RAM, CPU, 디스크, 청크/엔티티 수, 가동 시간, 지난번 종료 상태
 * - 보내지 않는 것: 플레이어 이름, 인원 수, 위치 등 플레이어 정보 전부 (엔티티 수에서도 플레이어는 뺌)
 * - feedbackLatest: 마지막 익명 피드백 번호 (앱이 새 피드백이 있는지 알 수 있게)
 *
 * GET /feedback?after=<번호> (같은 토큰) → 디스코드 DM 으로 받은 익명 피드백 (보낸 사람 없이 번호·시각·종류·내용만)
 *
 * 지난번 종료 상태: monitor-state.yml 에 "켜져 있음"을 적어 두고 정상 종료 때 지움.
 * 다음에 켤 때 그대로 남아 있으면 비정상 종료(터짐), 멈춘 채로 꺼졌으면 멈춤.
 */
public final class MonitorFeature {

    private static MonitorFeature current;

    private final JavaPlugin plugin;
    private final File stateFile;
    private final String bootId = Long.toHexString(new SecureRandom().nextLong());
    private final long startedAt = System.currentTimeMillis();

    private volatile long lastTickNanos = System.nanoTime();
    private volatile int chunks;
    private volatile int entities;
    private volatile boolean stallSaved;
    private String previousShutdown = "first";

    private HttpServer http;
    private ExecutorService executor;
    private Thread watcher;
    private BukkitTask tickTask;
    private BukkitTask countTask;
    private int port;
    private byte[] token = new byte[0];
    private String lastProblem = "";

    public MonitorFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.stateFile = new File(plugin.getDataFolder(), "monitor-state.yml");
    }

    /** 지난번 종료 상태: normal / crash / freeze / first */
    public String previousShutdown() {
        return previousShutdown;
    }

    public static MonitorFeature current() {
        return current;
    }

    public void start() {
        current = this;
        readPreviousShutdown();
        writeState(true, false);

        tickTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> lastTickNanos = System.nanoTime(), 1L, 1L);
        countTask = Bukkit.getScheduler().runTaskTimer(plugin, this::countWorld, 20L, 100L);

        watcher = new Thread(this::watchMainThread, "GSS-Monitor-Watcher");
        watcher.setDaemon(true);
        watcher.start();

        if (plugin.getConfig().getBoolean("monitor.enabled", true)) startHttp();
    }

    public void shutdown() {
        stopHttp();
        if (watcher != null) watcher.interrupt();
        if (tickTask != null) tickTask.cancel();
        if (countTask != null) countTask.cancel();
        // 정상 종료. 멈췄다가 꺼지는 중이면(stallSaved) 멈춤 기록은 남겨 둠
        writeState(false, stallSaved);
        if (current == this) current = null;
    }

    // ───────────────────────── HTTP ─────────────────────────

    private void startHttp() {
        var config = plugin.getConfig();
        String tokenText = config.getString("monitor.token", "");
        if (tokenText == null || tokenText.isBlank()) {
            tokenText = newToken();
            config.set("monitor.token", tokenText);
            plugin.saveConfig();
            plugin.getLogger().info("모니터 토큰을 새로 만들었습니다. 콘솔 gss monitor 로 확인하세요.");
        }
        token = tokenText.trim().getBytes(StandardCharsets.UTF_8);
        port = config.getInt("monitor.port", 25580);
        String bind = config.getString("monitor.bind", "0.0.0.0");
        try {
            http = HttpServer.create(new InetSocketAddress(bind, port), 16);
            executor = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "GSS-Monitor-HTTP");
                t.setDaemon(true);
                return t;
            });
            http.setExecutor(executor);
            http.createContext("/", this::handle);
            http.start();
            lastProblem = "";
            plugin.getLogger().info("모니터 주소를 열었습니다: 포트 " + port + " (/status)");
        } catch (IOException | RuntimeException e) {
            lastProblem = "포트 " + port + " 를 열 수 없음: " + e.getMessage();
            plugin.getLogger().warning("모니터 " + lastProblem + " (monitor.port 를 바꾸거나 다른 프로그램이 쓰는지 확인)");
            stopHttp();
        }
    }

    private void stopHttp() {
        if (http != null) http.stop(0);
        http = null;
        if (executor != null) executor.shutdownNow();
        executor = null;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            if (!"GET".equals(ex.getRequestMethod()) || !("/status".equals(path) || "/feedback".equals(path))) {
                send(ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String given = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : "";
            if (token.length == 0 || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) {
                send(ex, 401, "{\"error\":\"token\"}");
                return;
            }
            send(ex, 200, "/feedback".equals(path) ? feedbackJson(ex.getRequestURI().getRawQuery()) : statusJson());
        }
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    // ───────────────────────── 상태 수집 ─────────────────────────

    private void countWorld() {
        int c = 0, e = 0;
        for (World world : Bukkit.getWorlds()) {
            c += world.getChunkCount();
            e += world.getEntityCount() - world.getPlayerCount();
        }
        chunks = c;
        entities = Math.max(0, e);
    }

    private long tickAgoMs() {
        return (System.nanoTime() - lastTickNanos) / 1_000_000L;
    }

    /** 메인 스레드가 15초 넘게 멈추면 파일에 적어 둠 → 그대로 꺼지면 다음에 "멈춤 후 종료"로 보임 */
    private void watchMainThread() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            long ago = tickAgoMs();
            if (ago >= 15_000 && !stallSaved) {
                stallSaved = true;
                writeState(true, true);
            } else if (ago < 2_000 && stallSaved) {
                stallSaved = false;
                writeState(true, false);
            }
        }
    }

    String statusJson() {
        Json j = new Json();
        j.str("bootId", bootId);
        j.num("time", System.currentTimeMillis());
        j.num("uptimeSec", (System.currentTimeMillis() - startedAt) / 1000);
        j.str("previousShutdown", previousShutdown);
        j.str("version", Bukkit.getName() + " " + Bukkit.getMinecraftVersion());
        j.str("state", serverState());

        long ago = tickAgoMs();
        j.num("tickAgoMs", ago);
        j.bool("stalled", ago >= 10_000);
        double[] tps = Bukkit.getTPS();
        j.arr("tps", round(Math.min(20, tps[0])), round(Math.min(20, tps[1])), round(Math.min(20, tps[2])));
        j.num("mspt", round(Bukkit.getAverageTickTime()));

        var mem = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long afterGc = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() != MemoryType.HEAP) continue;
            MemoryUsage u = pool.getCollectionUsage();
            if (u != null) afterGc += u.getUsed();
        }
        long max = mem.getMax() > 0 ? mem.getMax() : Runtime.getRuntime().maxMemory();
        j.obj("heap", new Json().num("used", mem.getUsed()).num("committed", mem.getCommitted())
                .num("max", max).num("afterGc", afterGc));

        long sysTotal = -1, sysAvail = -1;
        double cpuSystem = -1, cpuProcess = -1, load = -1;
        int cores = Runtime.getRuntime().availableProcessors();
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            sysTotal = os.getTotalMemorySize();
            sysAvail = os.getFreeMemorySize();
            cpuSystem = os.getCpuLoad();
            cpuProcess = os.getProcessCpuLoad();
            load = os.getSystemLoadAverage();
            // 컨테이너가 아니면(전체 RAM 이 같으면) 캐시를 뺀 실제 여유인 MemAvailable 사용
            long[] meminfo = meminfo();
            if (meminfo != null && sysTotal > 0 && Math.abs(meminfo[0] - sysTotal) < sysTotal / 50) sysAvail = meminfo[1];
        }
        j.obj("system", new Json().num("total", sysTotal).num("available", sysAvail)
                .num("cpu", round(cpuSystem)).num("processCpu", round(cpuProcess))
                .num("cores", cores).num("load", round(load)));

        File dir = plugin.getServer().getWorldContainer();
        j.obj("disk", new Json().num("free", dir.getUsableSpace()).num("total", dir.getTotalSpace()));
        j.num("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        j.obj("world", new Json().num("chunks", chunks).num("entities", entities));
        FeedbackFeature fb = FeedbackFeature.current();
        j.num("feedbackLatest", fb == null ? 0 : fb.latestId());
        return j.toString();
    }

    /** 익명 피드백 목록 (after 번호 뒤의 것, 최대 50개). 보낸 사람 표시는 넣지 않음 */
    static String feedbackJson(String query) {
        long after = 0;
        if (query != null) for (String part : query.split("&")) {
            if (part.startsWith("after=")) {
                try {
                    after = Long.parseLong(part.substring(6));
                } catch (NumberFormatException ignored) {
                    // 0
                }
            }
        }
        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        com.google.gson.JsonArray list = new com.google.gson.JsonArray();
        FeedbackFeature fb = FeedbackFeature.current();
        root.addProperty("enabled", fb != null && fb.enabled());
        root.addProperty("latest", fb == null ? 0 : fb.latestId());
        if (fb != null) for (FeedbackFeature.Item i : fb.since(after, 50)) {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("id", i.id());
            o.addProperty("time", i.time());
            o.addProperty("kind", i.kind());
            o.addProperty("text", i.text());
            list.add(o);
        }
        root.add("items", list);
        return root.toString();
    }

    private String serverState() {
        try {
            var config = plugin.getConfig();
            if (config.getBoolean("server-state.maintenance", false)) return "maintenance";
            String openAt = config.getString("server-state.open-at", "");
            if (openAt != null && !openAt.isBlank()) {
                var at = java.time.LocalDateTime.parse(openAt.trim(), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        .atZone(java.time.ZoneId.of("Asia/Seoul"));
                if (java.time.ZonedDateTime.now(at.getZone()).isBefore(at)) return "before_open";
            }
        } catch (RuntimeException ignored) {
        }
        return "running";
    }

    /** /proc/meminfo 의 MemTotal, MemAvailable (바이트). 없으면 null */
    private static long[] meminfo() {
        Path p = Path.of("/proc/meminfo");
        if (!Files.isReadable(p)) return null;
        try {
            long total = -1, avail = -1;
            for (String line : Files.readAllLines(p)) {
                if (line.startsWith("MemTotal:")) total = kb(line);
                else if (line.startsWith("MemAvailable:")) avail = kb(line);
            }
            return total > 0 && avail >= 0 ? new long[]{total, avail} : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static long kb(String line) {
        return Long.parseLong(line.replaceAll("[^0-9]", "")) * 1024L;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ───────────────────────── 지난번 종료 상태 ─────────────────────────

    private void readPreviousShutdown() {
        if (!stateFile.exists()) {
            previousShutdown = "first";
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(stateFile);
        if (yaml.getBoolean("stalled", false)) previousShutdown = "freeze";
        else if (yaml.getBoolean("running", false)) previousShutdown = "crash";
        else previousShutdown = "normal";
        if (!previousShutdown.equals("normal")) {
            plugin.getLogger().warning("지난번 서버 종료가 정상이 아니었습니다 ("
                    + (previousShutdown.equals("freeze") ? "멈춘 채로 꺼짐" : "갑자기 꺼짐") + ")");
        }
    }

    private synchronized void writeState(boolean running, boolean stalled) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("running", running);
        yaml.set("stalled", stalled);
        yaml.set("updated", System.currentTimeMillis());
        try {
            yaml.save(stateFile);
        } catch (IOException e) {
            plugin.getLogger().warning("monitor-state.yml 저장 실패: " + e.getMessage());
        }
    }

    // ───────────────────────── 콘솔 ─────────────────────────

    public List<String> status() {
        List<String> out = new ArrayList<>();
        var config = plugin.getConfig();
        out.add("[GSS] 모니터: " + (http != null ? "열림 (포트 " + port + ")" : "닫힘"));
        if (!lastProblem.isEmpty()) out.add("  문제: " + lastProblem);
        out.add("  앱 서버 주소: <서버 IP 또는 도메인>:" + config.getInt("monitor.port", 25580));
        out.add("  앱 토큰: " + config.getString("monitor.token", "(없음)"));
        out.add("  지난번 종료: " + switch (previousShutdown) {
            case "normal" -> "정상";
            case "crash" -> "비정상 (갑자기 꺼짐)";
            case "freeze" -> "비정상 (멈춘 채로 꺼짐)";
            default -> "기록 없음 (처음 실행)";
        });
        double[] tps = Bukkit.getTPS();
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        out.add(String.format(Locale.ROOT, "  지금: TPS %.1f, MSPT %.1f, 힙 %d / %d MB",
                Math.min(20, tps[0]), Bukkit.getAverageTickTime(),
                heap.getUsed() >> 20, Runtime.getRuntime().maxMemory() >> 20));
        out.add("  토큰 바꾸기: gss monitor newtoken (앱에도 새 토큰을 넣어야 함)");
        return out;
    }

    public void newToken(Consumer<String> out) {
        String t = newToken();
        plugin.getConfig().set("monitor.token", t);
        plugin.saveConfig();
        token = t.getBytes(StandardCharsets.UTF_8);
        out.accept("[GSS] 새 모니터 토큰: " + t);
        out.accept("  앱 설정의 토큰도 바꿔 주세요. 예전 토큰은 이제 안 됩니다.");
    }

    private static String newToken() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 24; i++) sb.append(chars.charAt(random.nextInt(chars.length())));
        return sb.toString();
    }

    /** 아주 작은 JSON 빌더 (값은 숫자·불리언·영문 문자열만) */
    private static final class Json {
        private final StringBuilder sb = new StringBuilder("{");

        private Json key(String k) {
            if (sb.length() > 1) sb.append(',');
            sb.append('"').append(k).append("\":");
            return this;
        }

        Json num(String k, double v) {
            key(k);
            if (v == Math.rint(v) && Math.abs(v) < 1e15) sb.append((long) v);
            else sb.append(String.format(Locale.ROOT, "%.2f", v));
            return this;
        }

        Json bool(String k, boolean v) {
            key(k).sb.append(v);
            return this;
        }

        Json str(String k, String v) {
            key(k).sb.append('"').append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            return this;
        }

        Json arr(String k, double... vs) {
            key(k).sb.append('[');
            for (int i = 0; i < vs.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(String.format(Locale.ROOT, "%.2f", vs[i]));
            }
            sb.append(']');
            return this;
        }

        Json obj(String k, Json v) {
            key(k).sb.append(v);
            return this;
        }

        @Override
        public String toString() {
            return sb + "}";
        }
    }
}
