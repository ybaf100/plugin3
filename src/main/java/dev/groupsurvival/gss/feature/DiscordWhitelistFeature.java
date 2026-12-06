package dev.groupsurvival.gss.feature;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.groupsurvival.gss.util.FileLog;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 디스코드 화이트리스트 봇 (플러그인 안에서 직접 디스코드에 연결, 별도 라이브러리 없음).
 * - 정해진 채널에 마인크래프트 닉네임을 쓰면 화이트리스트에 등록
 * - 디스코드 계정 하나로 닉네임 여러 개 등록 가능 (친구 초대). 이미 등록된 닉네임은 그대로 둠
 * - 답장은 채널에 @멘션 (닉네임은 적지 않음), reply-delete-seconds(기본 30초) 뒤 답장만 지움. 참가자가 쓴 메시지는 지우지 않음
 * - 연결 정보·기록: discord-links.yml (닉네임 → 등록한 디스코드 ID), logs/시스템/디스코드.log
 *
 * - 봇에게 DM 을 보내면 익명 피드백·버그 제보로 받음 (FeedbackFeature, 감시 앱에 표시)
 *
 * 디스코드 개발자 포털에서 봇의 "MESSAGE CONTENT INTENT" 를 켜야 메시지 내용을 읽을 수 있음.
 */
public final class DiscordWhitelistFeature {

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final int INTENTS = (1 << 9) | (1 << 12) | (1 << 15); // GUILD_MESSAGES | DIRECT_MESSAGES | MESSAGE_CONTENT

    private final JavaPlugin plugin;
    private final FileLog log;
    private volatile boolean enabled;
    private volatile String token = "";
    private volatile String channelId = "";
    private volatile String roleId = "";
    private volatile boolean deleteMessages;
    private volatile long replyDeleteSeconds;
    private volatile boolean successReply;
    private volatile String startTitle = "";
    /** 서버 켜짐·꺼짐 알림 채널과 문구 (채널이 비면 안 보냄) */
    private volatile String statusChannel = "", statusStart = "", statusStop = "", statusCrash = "", statusRestart = "", statusRestarted = "";
    private volatile String statusOpen = "", statusDay = "", statusBorder = "";
    /** 오픈 이 분 전까지는 켜짐·꺼짐 알림을 보내지 않음 (준비하며 껐다 켜는 것) */
    private volatile long statusQuietMinutes = 60;
    /** 오픈 안내 때 핑할 역할 ID (everyone / here 도 가능, 비우면 핑 없음) */
    private volatile String pingRole = "";
    private volatile String startMessage = "";
    private volatile long startMessageMinutes = 60;
    /** 오픈 시각 (server-state.open-at, 한국시간). 이 시각 start-message-minutes 분 전에 안내를 한 번 보냄 */
    private volatile java.time.ZonedDateTime openAt;
    /** 안내를 이미 보낸 오픈 시각 (discord-links.yml 에 저장 → 재시작해도 다시 안 보냄, 오픈 시각을 바꾸면 다시 보냄) */
    private volatile String announcedFor = "";
    private volatile String apiBase = "";
    private volatile String gatewayUrl = "";
    /** 연결 세대: 다시 불러오거나 다시 연결하면 늘어남 → 예전 연결의 콜백은 무시 */
    private volatile int generation;
    private volatile String lastProblem = "";
    private final File linksFile;
    /** 등록 하나: 등록한 디스코드 ID, 닉네임, 마인크래프트 UUID */
    private record Link(String discord, String name, UUID uuid) {}
    private final Map<String, Link> links = new ConcurrentHashMap<>(); // 닉네임(소문자) → 등록 정보
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "GSS-Discord");
        t.setDaemon(true);
        return t;
    });

    private volatile WebSocket socket;
    private volatile ScheduledFuture<?> heartbeat;
    private volatile Integer sequence;
    private volatile boolean running;
    private volatile boolean ready;
    private volatile String botName = "?";
    private volatile int reconnectDelay = 5;
    private final StringBuilder buffer = new StringBuilder();

    private static DiscordWhitelistFeature current;

    public static DiscordWhitelistFeature current() {
        return current;
    }

    /** 이 닉네임을 등록한 디스코드 ID (없으면 null) */
    public String discordIdOf(String name) {
        Link link = links.get(name.toLowerCase(java.util.Locale.ROOT));
        return link == null ? null : link.discord();
    }

    public DiscordWhitelistFeature(JavaPlugin plugin, FileLog log) {
        current = this;
        this.plugin = plugin;
        this.log = log;
        this.linksFile = new File(plugin.getDataFolder(), "discord-links.yml");
        loadLinks();
        configure(plugin.getConfig().getConfigurationSection("discord"));
        timer.scheduleAtFixedRate(this::checkOpenNotice, 30, 30, TimeUnit.SECONDS);
    }

    /** 오픈 start-message-minutes 분 전 ~ 오픈 사이에 (아직 안 보냈으면) 채널에 안내를 한 번 보냄 */
    private synchronized void checkOpenNotice() {
        try {
            java.time.ZonedDateTime open = openAt;
            if (!ready || open == null || startMessage.isEmpty()) return;
            String key = open.toLocalDateTime().toString();
            if (key.equals(announcedFor)) return;
            java.time.ZonedDateTime now = java.time.ZonedDateTime.now(open.getZone());
            if (now.isBefore(open.minusMinutes(startMessageMinutes)) || !now.isBefore(open)) return; // 아직 이르거나 이미 오픈함
            announcedFor = key;
            saveLinks();
            postAnnouncement();
            plugin.getLogger().info("디스코드 봇: 오픈 전 화이트리스트 안내를 보냈습니다");
        } catch (RuntimeException e) {
            plugin.getLogger().warning("디스코드 봇: 오픈 안내 오류 " + e);
        }
    }

    private void configure(ConfigurationSection c) {
        if (c == null) c = new YamlConfiguration();
        enabled = c.getBoolean("enabled", false);
        token = c.getString("token", "").trim();
        channelId = c.getString("channel-id", "").trim();
        roleId = c.getString("required-role-id", "").trim();
        deleteMessages = c.getBoolean("delete-messages", false);
        long del = c.getLong("reply-delete-seconds", 30);
        replyDeleteSeconds = del <= 0 ? 30 : del; // 답장은 항상 지움 (예전 기본값 0 도 30초로)
        successReply = c.getBoolean("success-reply", false);
        startTitle = c.getString("start-title", DEFAULT_START_TITLE).trim();
        statusChannel = c.getString("status-channel-id", "").trim();
        statusStart = c.getString("status-start-message", "# 🟢 서버 켜짐").trim();
        statusStop = c.getString("status-stop-message", "# 🔴 서버 꺼짐").trim();
        statusRestart = c.getString("status-restart-message", "# 🔄 서버 재시작\n잠시 뒤 다시 켜집니다.").trim();
        statusRestarted = c.getString("status-restarted-message", "# 🟢 재시작 완료\n서버가 다시 켜졌습니다. 지금 접속할 수 있습니다.").trim();
        statusCrash = c.getString("status-crash-message", "# 🟠 서버 다시 켜짐\n서버가 예기치 않게 꺼졌다가 다시 켜졌습니다.").trim();
        statusOpen = c.getString("status-open-message", "# 🎉 서버 오픈\n지금부터 접속할 수 있습니다!\n{changes}").trim();
        statusDay = c.getString("status-day-message", "# 📅 {day}일차 시작\n{changes}").trim();
        statusBorder = c.getString("status-border-message", "# 🧱 월드보더 {stage}단계\n{change}").trim();
        statusQuietMinutes = Math.max(0, c.getLong("status-quiet-before-open-minutes", 60));
        pingRole = c.getString("start-ping-role-id", DEFAULT_PING_ROLE).trim().replaceAll("[<@&>]", "");
        startMessage = c.getString("start-message", DEFAULT_START_MESSAGE).trim();
        startMessageMinutes = Math.max(0, c.getLong("start-message-minutes-before", 180));
        openAt = null;
        String raw = plugin.getConfig().getString("server-state.open-at", "");
        if (raw != null && !raw.isBlank()) {
            try {
                openAt = java.time.LocalDateTime.parse(raw.trim(), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        .atZone(java.time.ZoneId.of("Asia/Seoul"));
            } catch (java.time.format.DateTimeParseException ignored) {
                // 형식 오류는 ServerStateFeature 가 알려 줌
            }
        }
        apiBase = c.getString("api-base", "https://discord.com/api/v10");
        gatewayUrl = c.getString("gateway-url", "wss://gateway.discord.gg/?v=10&encoding=json");
    }

    public void start() {
        if (!enabled) {
            problem("꺼져 있음 (config.yml 의 discord.enabled: false)", false);
            return;
        }
        if (token.isEmpty() || channelId.isEmpty()) {
            problem("discord.token 또는 discord.channel-id 가 비어 있어 연결하지 않습니다", true);
            return;
        }
        if (!channelId.matches("\\d{15,25}")) {
            problem("discord.channel-id 가 채널 ID(숫자) 형식이 아닙니다: " + channelId + " (따옴표 안에 숫자만)", true);
            return;
        }
        lastProblem = "";
        running = true;
        reconnectDelay = 5;
        connect(++generation);
    }

    /** 연결 끊기 (플러그인 종료 시 shutdown 도 같이) */
    public void stop() {
        running = false;
        ready = false;
        generation++;
        if (heartbeat != null) heartbeat.cancel(false);
        WebSocket ws = socket;
        socket = null;
        if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
    }

    public void shutdown() {
        stop();
        timer.shutdownNow();
    }

    // ───────────────────────── 서버 켜짐·꺼짐 알림 ─────────────────────────

    /**
     * 서버가 다 켜졌을 때 (previous: 지난번 종료 상태 normal / crash / freeze / first,
     * restartedBy: gss restart 로 다시 켜진 것이면 그 이유, 아니면 null). 비정상 종료가 먼저
     */
    public void serverStarted(String previous, String restartedBy) {
        if (quietBeforeOpen()) return;
        boolean abnormal = "crash".equals(previous) || "freeze".equals(previous);
        if (abnormal && !statusCrash.isEmpty()) sendStatus(statusCrash, false, ORANGE);
        else if (restartedBy != null && !statusRestarted.isEmpty()) sendStatus(statusRestarted, false, GREEN);
        else sendStatus(statusStart, false, GREEN);
    }

    /** 서버가 꺼질 때 (플러그인 종료 중이라 보낼 때까지 최대 5초 기다림). restart: gss restart 로 꺼지는 중 */
    public void serverStopping(boolean restart) {
        if (quietBeforeOpen()) return;
        if (restart && !statusRestart.isEmpty()) sendStatus(statusRestart, true, ORANGE);
        else sendStatus(statusStop, true, RED);
    }

    /** 일차 시작 (1일차 = 서버 오픈). changes: 그날 바뀌는 것 (월드보더·겉날개·경험치) */
    public void dayStarted(int day, List<String> changes) {
        String list = changes.isEmpty() ? "" : "- " + String.join("\n- ", changes);
        String text = (day == 1 ? statusOpen : statusDay).replace("{day}", String.valueOf(day)).replace("{changes}", list);
        sendStatus(text.strip(), false, day == 1 ? GOLD : BLUE);
    }

    /** 일차와 상관없는 월드보더 확장 (gss border expand 등) */
    public void borderChanged(int stage, String change) {
        sendStatus(statusBorder.replace("{stage}", String.valueOf(stage)).replace("{change}", change).strip(), false, PURPLE);
    }

    /** 오픈 status-quiet-before-open-minutes 분 전까지는 켜짐·꺼짐 알림을 안 보냄 */
    private boolean quietBeforeOpen() {
        java.time.ZonedDateTime open = openAt;
        return open != null && java.time.ZonedDateTime.now(open.getZone()).isBefore(open.minusMinutes(statusQuietMinutes));
    }

    private void sendStatus(String text, boolean wait, int color) {
        String channel = statusChannel;
        if (!enabled || token.isEmpty() || channel.isEmpty() || text.isEmpty()) return;
        if (!channel.matches("\\d{15,25}")) {
            problem("discord.status-channel-id 가 채널 ID(숫자) 형식이 아닙니다: " + channel, true);
            return;
        }
        JsonObject body = new JsonObject();
        body.add("embeds", embeds(embed(text, color, true)));
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray()); // 아무도 핑하지 않음
        body.add("allowed_mentions", mentions);
        HttpRequest req = request("/channels/" + channel + "/messages").timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build();
        Consumer<HttpResponse<String>> check = r -> {
            if (r.statusCode() / 100 != 2) problem("서버 켜짐·꺼짐 알림 실패 HTTP " + r.statusCode() + " " + r.body()
                    + " (status-channel-id 와 봇의 그 채널 메시지 보내기 권한 확인)", true);
        };
        if (wait) {
            try {
                check.accept(http.send(req, HttpResponse.BodyHandlers.ofString()));
            } catch (IOException | InterruptedException | RuntimeException e) {
                problem("서버 꺼짐 알림을 보내지 못했습니다 (" + e + ")", true);
            }
        } else {
            http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((r, error) -> {
                if (error != null) problem("서버 켜짐 알림을 보내지 못했습니다 (" + error + ")", true);
                else check.accept(r);
            });
        }
    }

    /** 콘솔 gss discord reload: config.yml 의 discord 부분만 다시 읽고 다시 연결 (서버 재시작 필요 없음) */
    public void reload(Consumer<String> out) {
        stop();
        YamlConfiguration file = YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "config.yml"));
        configure(file.getConfigurationSection("discord"));
        FeedbackFeature fb = FeedbackFeature.current();
        if (fb != null) fb.configure(file.getConfigurationSection("feedback"));
        start();
        out.accept(enabled && running ? "[GSS] 디스코드 설정을 다시 읽었습니다. 연결 중… (잠시 뒤 gss discord 로 확인)"
                : "[GSS] 디스코드 봇을 시작하지 않았습니다: " + lastProblem);
    }

    private void problem(String text, boolean warn) {
        lastProblem = text;
        if (warn) plugin.getLogger().warning("디스코드 봇: " + text);
        else plugin.getLogger().info("디스코드 봇: " + text);
    }

    // ───────────────────────── 게이트웨이 연결 ─────────────────────────

    private void connect(int gen) {
        if (!running || gen != generation) return;
        synchronized (buffer) {
            buffer.setLength(0);
        }
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15)).buildAsync(URI.create(gatewayUrl), new Listener(gen))
                .whenComplete((ws, error) -> {
                    if (error != null && gen == generation) {
                        Throwable cause = error.getCause() != null ? error.getCause() : error;
                        problem("디스코드에 접속하지 못했습니다 (" + cause + "), " + reconnectDelay + "초 뒤 다시 시도", true);
                        scheduleReconnect(gen);
                    }
                });
    }

    /** 끊긴 연결 하나당 한 번만 다시 연결 (onClose·onError 가 둘 다 와도) */
    private synchronized void scheduleReconnect(int gen) {
        if (gen != generation) return;
        ready = false;
        socket = null;
        if (heartbeat != null) heartbeat.cancel(false);
        if (!running) return;
        int next = ++generation;
        int delay = reconnectDelay;
        reconnectDelay = Math.min(300, reconnectDelay * 2);
        timer.schedule(() -> connect(next), delay, TimeUnit.SECONDS);
    }

    private final class Listener implements WebSocket.Listener {
        private final int gen;

        Listener(int gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket ws) {
            if (gen == generation) socket = ws;
            else ws.sendClose(WebSocket.NORMAL_CLOSURE, "old");
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (gen != generation) return null;
            String text = null;
            synchronized (buffer) {
                buffer.append(data);
                if (last) {
                    text = buffer.toString();
                    buffer.setLength(0);
                }
            }
            if (text != null) {
                try {
                    handle(ws, JsonParser.parseString(text).getAsJsonObject());
                } catch (RuntimeException e) {
                    plugin.getLogger().warning("디스코드 봇: 메시지 처리 오류 " + e);
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            if (gen != generation) return null;
            String fatal = switch (status) {
                case 4004 -> "토큰이 잘못됐습니다 (discord.token). 개발자 포털 Bot 화면에서 Reset Token 으로 새로 복사해 넣으세요";
                case 4014 -> "개발자 포털 Bot 화면의 MESSAGE CONTENT INTENT 를 켜야 합니다";
                case 4013 -> "잘못된 intents 값 (플러그인 문제)";
                case 4012 -> "지원하지 않는 API 버전 (플러그인 문제)";
                default -> null;
            };
            if (fatal != null) {
                problem(fatal + ". 고친 뒤 콘솔에서 gss discord reload", true);
                running = false;
            } else if (running) {
                plugin.getLogger().info("디스코드 봇: 연결이 끊겨 다시 연결합니다 (" + status + " " + reason + ")");
            }
            scheduleReconnect(gen);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            if (gen != generation) return;
            problem("연결 오류 " + error, true);
            scheduleReconnect(gen);
        }
    }

    private void send(WebSocket ws, JsonObject payload) {
        ws.sendText(payload.toString(), true);
    }

    private void handle(WebSocket ws, JsonObject payload) {
        int op = payload.get("op").getAsInt();
        if (payload.has("s") && !payload.get("s").isJsonNull()) sequence = payload.get("s").getAsInt();
        switch (op) {
            case 10 -> { // HELLO → 하트비트 시작 + 로그인
                long interval = payload.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                if (heartbeat != null) heartbeat.cancel(false);
                heartbeat = timer.scheduleAtFixedRate(() -> {
                    JsonObject beat = new JsonObject();
                    beat.addProperty("op", 1);
                    if (sequence == null) beat.add("d", null);
                    else beat.addProperty("d", sequence);
                    send(ws, beat);
                }, (long) (interval * Math.random()), interval, TimeUnit.MILLISECONDS);
                JsonObject identify = new JsonObject();
                identify.addProperty("op", 2);
                JsonObject d = new JsonObject();
                d.addProperty("token", token);
                d.addProperty("intents", INTENTS);
                JsonObject props = new JsonObject();
                props.addProperty("os", "linux");
                props.addProperty("browser", "GroupSurvivalSystem");
                props.addProperty("device", "GroupSurvivalSystem");
                d.add("properties", props);
                identify.add("d", d);
                send(ws, identify);
            }
            case 1 -> { // 서버가 하트비트 요청
                JsonObject beat = new JsonObject();
                beat.addProperty("op", 1);
                if (sequence == null) beat.add("d", null);
                else beat.addProperty("d", sequence);
                send(ws, beat);
            }
            case 7, 9 -> ws.sendClose(4000, "reconnect"); // 다시 연결 요청 / 세션 무효 → 새로 연결
            case 0 -> dispatch(payload.get("t").getAsString(), payload.getAsJsonObject("d"));
            default -> {
            }
        }
    }

    private void dispatch(String type, JsonObject d) {
        if (type.equals("READY")) {
            ready = true;
            reconnectDelay = 5;
            JsonObject user = d.getAsJsonObject("user");
            botName = user.get("username").getAsString();
            lastProblem = "";
            plugin.getLogger().info("디스코드 봇 연결됨: " + botName + " (채널 " + channelId + ")");
            checkChannel();
            checkOpenNotice();
            return;
        }
        if (!type.equals("MESSAGE_CREATE")) return;
        JsonObject author = d.getAsJsonObject("author");
        if (author == null || (author.has("bot") && author.get("bot").getAsBoolean())) return;
        if (!d.has("guild_id")) { // 봇에게 온 DM = 피드백
            feedback(author.get("id").getAsString(), str(d, "channel_id"), str(d, "content"), d.has("attachments") && !d.getAsJsonArray("attachments").isEmpty());
            return;
        }
        if (!channelId.equals(str(d, "channel_id"))) return;
        if (!registrationOpen()) return; // 오픈 안내(오픈 start-message-minutes-before 분 전) 전에 쓴 메시지는 무시
        String userId = author.get("id").getAsString();
        String messageId = str(d, "id");
        String content = str(d, "content").trim();
        if (deleteMessages) deleteMessage(messageId);
        String reactTo = deleteMessages ? null : messageId; // 지운 메시지에는 반응을 못 닮
        if (!roleId.isEmpty() && !hasRole(d, roleId)) {
            reply(userId, "⛔ 등록할 수 없음", "이 채널에서 등록할 수 있는 역할이 없습니다.", RED);
            return;
        }
        if (!NAME.matcher(content).matches()) {
            reply(userId, "⚠️ 닉네임 형식이 아님", "마인크래프트 닉네임만 입력해 주세요 (영문·숫자·밑줄, 3~16자).", YELLOW);
            return;
        }
        register(userId, author.get("username").getAsString(), content, reactTo);
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private static boolean hasRole(JsonObject message, String role) {
        JsonObject member = message.getAsJsonObject("member");
        if (member == null || !member.has("roles")) return false;
        JsonArray roles = member.getAsJsonArray("roles");
        for (JsonElement r : roles) if (role.equals(r.getAsString())) return true;
        return false;
    }

    // ───────────────────────── 화이트리스트 등록 ─────────────────────────

    private void register(String userId, String discordName, String name, String messageId) {
        // 정품 계정 확인 (모장 조회, 비동기)
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            UUID id;
            String realName;
            if (Bukkit.getOnlineMode()) {
                PlayerProfile profile = Bukkit.createProfile(name);
                if (!profile.complete(false) || profile.getId() == null) {
                    reply(userId, "❌ 없는 닉네임", "없는 마인크래프트 닉네임입니다. 철자를 확인해 주세요.", RED);
                    return;
                }
                id = profile.getId();
                realName = profile.getName() == null ? name : profile.getName();
            } else {
                id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
                realName = name;
            }
            final UUID uuid = id;
            final String finalName = realName;
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                // 한 디스코드 계정이 닉네임 여러 개 등록 가능 (친구 초대). 이미 등록된 닉네임이면 그대로 둠
                String key = finalName.toLowerCase(java.util.Locale.ROOT);
                Link existing = links.get(key);
                String title, done;
                int color;
                if (existing != null && existing.uuid().equals(uuid)) {
                    whitelist("add", finalName); // 관리자가 화이트리스트에서 손으로 뺐을 수도 있으니 다시 넣음 (이미 있으면 무시됨)
                    title = "☑️ 이미 등록됨";
                    done = "이미 등록된 닉네임입니다. 화이트리스트에 들어 있습니다.";
                    color = GREY;
                } else {
                    // 닉네임을 바꾼 계정(같은 UUID, 다른 이름)의 옛 기록은 정리
                    links.entrySet().removeIf(e -> e.getValue().uuid().equals(uuid));
                    whitelist("add", finalName); // 바닐라 명령어로 (화이트리스트 목록에 닉네임까지 기록됨)
                    links.put(key, new Link(userId, finalName, uuid));
                    saveLinks();
                    log.write("시스템/디스코드.log", FileLog.line("디스코드 " + discordName + "(" + userId + ")가 " + finalName
                            + " 화이트리스트 등록 (이 계정 등록 " + countFor(userId) + "개)"));
                    title = "✅ 등록 완료";
                    done = "화이트리스트에 등록됐습니다.";
                    color = GREEN;
                }
                // 성공: 쓴 메시지에 ✅ 반응. 반응을 못 달면(권한 없음 등) 글로 답장
                if (messageId == null) reply(userId, title, done, color);
                else react(messageId, ok -> {
                    if (!ok || successReply) reply(userId, title, done, color);
                });
            });
        });
    }

    // ───────────────────────── DM 피드백 ─────────────────────────

    /** DM 하나를 익명 피드백으로 받고 DM 으로 답장 (보낸 사람·디스코드 ID 는 기록하지 않음) */
    private void feedback(String userId, String dmChannel, String content, boolean hasFiles) {
        FeedbackFeature fb = FeedbackFeature.current();
        if (fb == null || dmChannel.isEmpty()) return;
        FeedbackFeature.Result result = fb.submit(userId, content);
        JsonObject e = switch (result) {
            case ACCEPTED -> {
                boolean bug = FeedbackFeature.looksLikeBug(content);
                yield embed("📨 " + (bug ? "버그 제보" : "피드백") + " 전달됨",
                        "운영자에게 **익명**으로 전달됐습니다. 고마워요!"
                                + (hasFiles ? "\n(사진·파일은 전달되지 않아요. 내용을 글로 적어 주세요)" : "")
                                + (bug ? "" : "\n\n버그 제보는 `버그`로 시작해 주세요. 예) 버그 상자가 안 열려요"), GREEN);
            }
            case EMPTY -> embed("✏️ 내용이 없음", hasFiles
                    ? "사진·파일은 전달되지 않아요. 피드백이나 버그 내용을 글로 적어 보내 주세요."
                    : "피드백이나 버그 내용을 글로 적어 보내 주세요.", YELLOW);
            case BLOCKED -> embed("⛔ 피드백 차단됨", "운영자가 이 계정의 피드백을 막아 두어 전달되지 않았습니다.", RED);
            case DISABLED -> embed("💤 피드백을 받지 않는 중", "지금은 피드백을 받지 않습니다.", GREY);
        };
        JsonObject body = new JsonObject();
        body.add("embeds", embeds(e));
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        body.add("allowed_mentions", mentions);
        http.sendAsync(request("/channels/" + dmChannel + "/messages").header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString()).whenComplete((r, error) -> {
            if (error != null || r.statusCode() / 100 != 2) {
                plugin.getLogger().warning("디스코드 봇: 피드백 DM 답장 실패 (" + (error != null ? error.toString() : "HTTP " + r.statusCode()) + ")");
            }
        });
        if (result == FeedbackFeature.Result.ACCEPTED) plugin.getLogger().info("새 익명 피드백이 왔습니다 (gss feedback 로 보기)");
    }

    private void whitelist(String action, String name) {
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:whitelist " + action + " " + name);
    }

    // ───────────────────────── 디스코드 REST ─────────────────────────

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(apiBase + path)).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bot " + token)
                .header("User-Agent", "DiscordBot (GroupSurvivalSystem, 1.0)");
    }

    private void deleteMessage(String messageId) {
        http.sendAsync(request("/channels/" + channelId + "/messages/" + messageId).DELETE().build(), HttpResponse.BodyHandlers.discarding())
                .thenAccept(r -> {
                    if (r.statusCode() == 403) plugin.getLogger().warning("디스코드 봇: 메시지를 지울 권한(메시지 관리)이 없습니다.");
                });
    }

    /** 메시지에 ✅ 반응 (반응 추가 + 메시지 기록 보기 권한 필요) */
    private void react(String messageId, Consumer<Boolean> done) {
        HttpRequest req = request("/channels/" + channelId + "/messages/" + messageId + "/reactions/%E2%9C%85/@me")
                .PUT(HttpRequest.BodyPublishers.noBody()).build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((r, error) -> {
            boolean ok = error == null && r.statusCode() / 100 == 2;
            if (!ok) {
                problem("✅ 반응을 달지 못했습니다 (" + (error != null ? error.toString() : "HTTP " + r.statusCode() + " " + r.body())
                        + "). 봇 권한에 반응 추가(Add Reactions)·메시지 기록 보기(Read Message History)가 있는지 확인하세요. 대신 글로 답장합니다", true);
            }
            done.accept(ok);
        });
    }

    /** 연결 직후 채널을 볼 수 있는지 확인 (채널 ID·권한 문제를 바로 알려 줌) */
    private void checkChannel() {
        http.sendAsync(request("/channels/" + channelId).GET().build(), HttpResponse.BodyHandlers.ofString()).whenComplete((r, error) -> {
            if (error != null) return;
            int code = r.statusCode();
            if (code == 404) problem("채널을 찾을 수 없습니다 (discord.channel-id 확인, 채널 우클릭 → ID 복사)", true);
            else if (code == 403) problem("봇이 그 채널을 볼 수 없습니다. 봇을 서버에 초대했는지, 채널 권한에 채널 보기·메시지 보내기·반응 추가·메시지 기록 보기가 있는지 확인하세요", true);
            else if (code / 100 == 2) {
                try {
                    String name = JsonParser.parseString(r.body()).getAsJsonObject().get("name").getAsString();
                    plugin.getLogger().info("디스코드 봇: #" + name + " 채널에서 닉네임을 받습니다");
                } catch (RuntimeException ignored) {
                    // 이름 없는 채널
                }
            }
        });
    }

    static final String DEFAULT_PING_ROLE = "1210557854575099974"; // 오픈 안내 때 핑할 참가자 역할
    static final String DEFAULT_START_TITLE = "📢 화이트리스트 등록 시작";
    static final String DEFAULT_START_MESSAGE = "플레이어 닉네임 적으면 화이트리스트 등록됨";

    // 임베드 왼쪽 띠 색
    static final int BLURPLE = 0x5865F2, GREEN = 0x2ECC71, RED = 0xE74C3C, YELLOW = 0xFEE75C, GREY = 0x95A5A6,
            ORANGE = 0xE67E22, GOLD = 0xF1C40F, BLUE = 0x3498DB, PURPLE = 0x9B59B6;

    /**
     * 글 → 디스코드 임베드. 첫 줄이 "# 제목" (## · ### 도 됨) 이면 임베드 제목, 나머지는 본문.
     * 제목 줄이 없으면 전부 본문. timestamp: 임베드 아래에 보낸 시각 표시
     */
    static JsonObject embed(String text, int color, boolean timestamp) {
        String title = null, body = text == null ? "" : text.strip();
        if (body.startsWith("#")) {
            int nl = body.indexOf('\n');
            String first = nl < 0 ? body : body.substring(0, nl);
            title = first.replaceFirst("^#+\\s*", "").strip();
            body = nl < 0 ? "" : body.substring(nl + 1).strip();
        }
        JsonObject e = new JsonObject();
        if (title != null && !title.isEmpty()) e.addProperty("title", limit(title, 256));
        if (!body.isEmpty()) e.addProperty("description", limit(body, 4096));
        e.addProperty("color", color);
        if (timestamp) e.addProperty("timestamp", java.time.Instant.now().toString());
        return e;
    }

    /** 제목 + 본문으로 임베드 (제목이 비면 본문만) */
    static JsonObject embed(String title, String body, int color) {
        return embed(title == null || title.isBlank() ? body : "# " + title.strip() + "\n" + body, color, false);
    }

    private static String limit(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static JsonArray embeds(JsonObject embed) {
        JsonArray a = new JsonArray();
        a.add(embed);
        return a;
    }

    /** 오픈 안내를 채널에 보냄 (start-ping-role-id 가 있으면 임베드 위에 그 역할 핑) */
    private void postAnnouncement() {
        String role = pingRole;
        String ping = role.isEmpty() ? "" : role.equalsIgnoreCase("everyone") ? "@everyone"
                : role.equalsIgnoreCase("here") ? "@here" : "<@&" + role + ">";
        post(ping, announcement(), null, null, 0, role.isEmpty() ? null : role);
    }

    /** 오픈 안내 임베드 ({open} = 오픈 시각) */
    private JsonObject announcement() {
        java.time.ZonedDateTime open = openAt;
        String when = open == null ? "" : open.format(java.time.format.DateTimeFormatter.ofPattern("M월 d일 HH:mm"));
        return embed(startTitle, startMessage.replace("{open}", when), BLURPLE);
    }

    /** 채널에 "@사용자 + 임베드(제목·내용)" 답장 (닉네임은 적지 않음), reply-delete-seconds 뒤 답장만 지움 */
    private void reply(String userId, String title, String text, int color) {
        JsonObject e = embed(title, text, color);
        JsonObject footer = new JsonObject();
        footer.addProperty("text", "이 메시지는 " + replyDeleteSeconds + "초 뒤 사라집니다");
        e.add("footer", footer);
        post("<@" + userId + ">", e, userId, null, replyDeleteSeconds);
    }

    /**
     * 콘솔 gss discord test [문구]: 채널에 "[테스트] 문구" 를 보내 봄 (문구를 비우면 오픈 안내 문구).
     * 게이트웨이 연결과 상관없이 토큰·채널 ID·메시지 보내기 권한을 바로 확인할 수 있음.
     */
    public void test(String text, Consumer<String> out) {
        if (token.isEmpty() || channelId.isEmpty()) {
            out.accept("[GSS] discord.token 과 discord.channel-id 를 먼저 넣고 gss discord reload 하세요.");
            return;
        }
        boolean custom = text != null && !text.isBlank();
        String message = custom ? "[테스트]" : startMessage.isEmpty() ? "[테스트] 디스코드 봇 테스트 메시지" : "[테스트] (역할 핑은 실제 안내 때만)";
        JsonObject embed = custom ? embed(text.trim().replace("\\n", "\n"), BLURPLE, false) : startMessage.isEmpty() ? null : announcement();
        out.accept("[GSS] 디스코드 채널 " + channelId + " 에 보내는 중: " + message + (embed == null ? "" : " + 임베드 " + embed));
        post(message, embed, null, result -> plugin.getServer().getScheduler().runTask(plugin, () -> {
            out.accept(result);
            if (!running || !ready) {
                out.accept("[GSS] 참고: 지금 봇 연결 상태는 \"" + (!enabled ? "꺼짐 (discord.enabled: false)" : !running ? "멈춤" : "연결 중")
                        + "\" 입니다. 메시지 보내기는 연결 없이도 되지만, 닉네임 등록은 연결돼 있어야 받습니다.");
            }
        }), 0);
    }

    /** deleteAfter 초 뒤 지움 (0 = 안 지움) */
    private void post(String content, JsonObject embed, String mentionUser, Consumer<String> result, long deleteAfter) {
        post(content, embed, mentionUser, result, deleteAfter, null);
    }

    /** pingRole: 핑을 허용할 역할 ID 또는 everyone / here (null 이면 역할·전체 핑 막음) */
    private void post(String content, JsonObject embed, String mentionUser, Consumer<String> result, long deleteAfter, String pingRole) {
        JsonObject body = new JsonObject();
        if (content != null && !content.isEmpty()) body.addProperty("content", content);
        if (embed != null) body.add("embeds", embeds(embed));
        JsonObject mentions = new JsonObject();
        JsonArray parse = new JsonArray();
        if (pingRole != null && (pingRole.equalsIgnoreCase("everyone") || pingRole.equalsIgnoreCase("here"))) parse.add("everyone");
        mentions.add("parse", parse);
        if (pingRole != null && !parse.contains(new com.google.gson.JsonPrimitive("everyone"))) {
            JsonArray roles = new JsonArray();
            roles.add(pingRole);
            mentions.add("roles", roles);
        }
        if (mentionUser != null) {
            JsonArray users = new JsonArray();
            users.add(mentionUser);
            mentions.add("users", users);
        }
        body.add("allowed_mentions", mentions);
        boolean isReply = mentionUser != null;
        HttpRequest req = request("/channels/" + channelId + "/messages").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((r, error) -> {
            if (error != null) {
                String why = "디스코드에 접속하지 못했습니다 (" + error + ")";
                if (result != null) result.accept("[GSS] 실패: " + why);
                else problem(why, true);
                return;
            }
            if (r.statusCode() / 100 != 2) {
                String hint = switch (r.statusCode()) {
                    case 401 -> "토큰이 잘못됐습니다 (discord.token)";
                    case 403 -> "봇에게 이 채널의 채널 보기·메시지 보내기 권한이 없습니다";
                    case 404 -> "채널을 찾을 수 없습니다 (discord.channel-id 확인)";
                    default -> "봇에게 이 채널의 메시지 보내기 권한이 있는지 확인";
                };
                String why = (result != null ? "테스트 메시지" : isReply ? "답장" : "시작 안내") + " 실패 HTTP " + r.statusCode() + " " + r.body() + " (" + hint + ")";
                problem(why, true);
                if (result != null) result.accept("[GSS] 실패: " + why);
                return;
            }
            if (result != null) result.accept("[GSS] 보냈습니다. 디스코드 채널에서 확인하세요.");
            if (deleteAfter <= 0) return;
            try {
                String id = JsonParser.parseString(r.body()).getAsJsonObject().get("id").getAsString();
                timer.schedule(() -> deleteMessage(id), deleteAfter, TimeUnit.SECONDS);
            } catch (RuntimeException ignored) {
                // 지우기 실패는 무시
            }
        });
    }

    // ───────────────────────── 기록 ─────────────────────────

    private void loadLinks() {
        if (!linksFile.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(linksFile);
        announcedFor = yaml.getString("open-notice-sent-for", "");
        // 지금 형식: names.<닉네임 소문자>.discord / name / uuid
        var names = yaml.getConfigurationSection("names");
        if (names != null) for (String key : names.getKeys(false)) {
            addLoaded(names.getString(key + ".discord"), names.getString(key + ".name"), names.getString(key + ".uuid"));
        }
        // 예전 형식 (디스코드 계정 하나당 하나): links.<디스코드 ID>.name / uuid → 다음 저장 때 새 형식으로 바뀜
        var old = yaml.getConfigurationSection("links");
        if (old != null) for (String discordId : old.getKeys(false)) {
            addLoaded(discordId, old.getString(discordId + ".name"), old.getString(discordId + ".uuid"));
        }
    }

    private void addLoaded(String discord, String name, String id) {
        if (discord == null || name == null || id == null) return;
        try {
            links.putIfAbsent(name.toLowerCase(java.util.Locale.ROOT), new Link(discord, name, UUID.fromString(id)));
        } catch (IllegalArgumentException ignored) {
            // 잘못된 줄은 무시
        }
    }

    private long countFor(String discordId) {
        return links.values().stream().filter(l -> l.discord().equals(discordId)).count();
    }

    private void saveLinks() {
        YamlConfiguration yaml = new YamlConfiguration();
        if (!announcedFor.isEmpty()) yaml.set("open-notice-sent-for", announcedFor);
        for (Map.Entry<String, Link> e : links.entrySet()) {
            String path = "names." + e.getKey();
            yaml.set(path + ".discord", e.getValue().discord());
            yaml.set(path + ".name", e.getValue().name());
            yaml.set(path + ".uuid", e.getValue().uuid().toString());
        }
        try {
            yaml.save(linksFile);
        } catch (IOException e) {
            plugin.getLogger().warning("discord-links.yml 저장 실패: " + e.getMessage());
        }
    }

    /** 등록을 받기 시작하는 시각 (오픈 start-message-minutes-before 분 전). 오픈 시각이 없으면 null = 항상 받음 */
    private java.time.ZonedDateTime registrationStart() {
        java.time.ZonedDateTime open = openAt;
        return open == null ? null : open.minusMinutes(startMessageMinutes);
    }

    /** 지금 닉네임 등록을 받는지 (오픈 안내 시각부터) */
    public boolean registrationOpen() {
        java.time.ZonedDateTime start = registrationStart();
        return start == null || !java.time.ZonedDateTime.now(start.getZone()).isBefore(start);
    }

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("[GSS] 디스코드 봇: " + (!running ? "멈춤" : ready ? "연결됨 (" + botName + ")" : "연결 중")
                + ", 채널 " + (channelId.isEmpty() ? "(설정 안 됨)" : channelId) + ", 등록된 닉네임 " + links.size() + "개 (디스코드 계정 "
                + links.values().stream().map(Link::discord).distinct().count() + "명)");
        java.time.ZonedDateTime start = registrationStart();
        out.add("[GSS] 닉네임 등록: " + (start == null ? "항상 받음 (오픈 시각 없음)"
                : (registrationOpen() ? "받는 중" : "아직 안 받음") + " (" + start.format(java.time.format.DateTimeFormatter.ofPattern("MM월 dd일 HH:mm"))
                + " 오픈 안내부터, 그 전에 쓴 메시지는 무시)"));
        if (!lastProblem.isEmpty()) out.add("[GSS] 마지막 문제: " + lastProblem);
        if (!org.bukkit.Bukkit.hasWhitelist()) out.add("[GSS] 주의: 서버 화이트리스트가 꺼져 있습니다 (콘솔: whitelist on)");
        return out;
    }

    /** 콘솔: 등록 해제 + 화이트리스트에서 빼기. 닉네임이면 그 하나, 디스코드 ID면 그 계정이 등록한 닉네임 전부 */
    public void unlink(String nameOrId, Consumer<String> out) {
        List<Link> removed = new ArrayList<>();
        Link byName = links.remove(nameOrId.toLowerCase(java.util.Locale.ROOT));
        if (byName != null) removed.add(byName);
        else links.entrySet().removeIf(e -> {
            if (!e.getValue().discord().equals(nameOrId)) return false;
            removed.add(e.getValue());
            return true;
        });
        if (removed.isEmpty()) {
            out.accept("[GSS] 디스코드로 등록된 기록이 없습니다: " + nameOrId);
            return;
        }
        for (Link l : removed) {
            whitelist("remove", l.name());
            out.accept("[GSS] " + l.name() + " (디스코드 " + l.discord() + ") 연결 해제, 화이트리스트에서 뺌");
        }
        saveLinks();
        log.write("시스템/디스코드.log", FileLog.line("콘솔에서 등록 해제: "
                + String.join(", ", removed.stream().map(Link::name).toList())));
    }
}
