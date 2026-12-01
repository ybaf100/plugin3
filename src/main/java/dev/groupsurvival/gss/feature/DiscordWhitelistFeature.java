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
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 디스코드 화이트리스트 봇 (플러그인 안에서 직접 디스코드에 연결, 별도 라이브러리 없음).
 * - 정해진 채널에 마인크래프트 닉네임을 쓰면 화이트리스트에 등록
 * - 디스코드 계정 하나당 닉네임 하나 (다시 쓰면 이전 닉네임은 빠지고 새 닉네임으로 바뀜)
 * - 답장에는 닉네임을 적지 않음. delete-messages: true 면 쓴 메시지를 지움(메시지 관리 권한 필요), reply-delete-seconds 로 답장도 지울 수 있음
 * - 연결 정보·기록: discord-links.yml (디스코드 ID ↔ 닉네임), logs/시스템/디스코드.log
 *
 * 디스코드 개발자 포털에서 봇의 "MESSAGE CONTENT INTENT" 를 켜야 메시지 내용을 읽을 수 있음.
 */
public final class DiscordWhitelistFeature {

    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final int INTENTS = (1 << 9) | (1 << 15); // GUILD_MESSAGES | MESSAGE_CONTENT

    private final JavaPlugin plugin;
    private final FileLog log;
    private final String token;
    private final String channelId;
    private final String roleId;
    private final boolean deleteMessages;
    private final long replyDeleteSeconds;
    private final String apiBase;
    private final String gatewayUrl;
    private final File linksFile;
    private final Map<String, String> links = new ConcurrentHashMap<>(); // 디스코드 ID → 닉네임
    private final Map<String, UUID> linkIds = new ConcurrentHashMap<>(); // 디스코드 ID → 마인크래프트 UUID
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

    public DiscordWhitelistFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        var config = plugin.getConfig();
        this.token = config.getString("discord.token", "").trim();
        this.channelId = config.getString("discord.channel-id", "").trim();
        this.roleId = config.getString("discord.required-role-id", "").trim();
        this.deleteMessages = config.getBoolean("discord.delete-messages", false);
        this.replyDeleteSeconds = Math.max(0, config.getLong("discord.reply-delete-seconds", 0));
        this.apiBase = config.getString("discord.api-base", "https://discord.com/api/v10");
        this.gatewayUrl = config.getString("discord.gateway-url", "wss://gateway.discord.gg/?v=10&encoding=json");
        this.linksFile = new File(plugin.getDataFolder(), "discord-links.yml");
        loadLinks();
    }

    public void start() {
        if (token.isEmpty() || channelId.isEmpty()) {
            plugin.getLogger().warning("디스코드 봇: discord.token 또는 discord.channel-id 가 비어 있어 연결하지 않습니다.");
            return;
        }
        running = true;
        connect();
    }

    public void stop() {
        running = false;
        if (heartbeat != null) heartbeat.cancel(false);
        WebSocket ws = socket;
        if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
        timer.shutdownNow();
    }

    // ───────────────────────── 게이트웨이 연결 ─────────────────────────

    private void connect() {
        if (!running) return;
        synchronized (buffer) {
            buffer.setLength(0);
        }
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15)).buildAsync(URI.create(gatewayUrl), new Listener())
                .whenComplete((ws, error) -> {
                    if (error != null) {
                        plugin.getLogger().warning("디스코드 봇: 연결 실패 (" + error.getMessage() + "), " + reconnectDelay + "초 뒤 다시 시도");
                        scheduleReconnect();
                    } else {
                        socket = ws;
                    }
                });
    }

    private void scheduleReconnect() {
        ready = false;
        if (heartbeat != null) heartbeat.cancel(false);
        if (!running) return;
        int delay = reconnectDelay;
        reconnectDelay = Math.min(300, reconnectDelay * 2);
        timer.schedule(this::connect, delay, TimeUnit.SECONDS);
    }

    private final class Listener implements WebSocket.Listener {
        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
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
            if (status == 4004) {
                plugin.getLogger().warning("디스코드 봇: 토큰이 잘못됐습니다 (discord.token). 연결을 멈춥니다.");
                running = false;
            } else if (status == 4014) {
                plugin.getLogger().warning("디스코드 봇: 개발자 포털에서 MESSAGE CONTENT INTENT 를 켜야 합니다. 연결을 멈춥니다.");
                running = false;
            } else if (running) {
                plugin.getLogger().info("디스코드 봇: 연결이 끊겨 다시 연결합니다 (" + status + " " + reason + ")");
            }
            scheduleReconnect();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            plugin.getLogger().warning("디스코드 봇: 연결 오류 " + error.getMessage());
            scheduleReconnect();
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
            plugin.getLogger().info("디스코드 봇 연결됨: " + botName + " (채널 " + channelId + ")");
            return;
        }
        if (!type.equals("MESSAGE_CREATE")) return;
        if (!channelId.equals(str(d, "channel_id"))) return;
        JsonObject author = d.getAsJsonObject("author");
        if (author == null || (author.has("bot") && author.get("bot").getAsBoolean())) return;
        String userId = author.get("id").getAsString();
        String messageId = str(d, "id");
        String content = str(d, "content").trim();
        if (deleteMessages) deleteMessage(messageId);
        if (!roleId.isEmpty() && !hasRole(d, roleId)) {
            reply(userId, "이 채널에서 등록할 수 있는 역할이 없습니다.");
            return;
        }
        if (!NAME.matcher(content).matches()) {
            reply(userId, "마인크래프트 닉네임만 입력해 주세요 (영문·숫자·밑줄, 3~16자).");
            return;
        }
        register(userId, author.get("username").getAsString(), content);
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

    private void register(String userId, String discordName, String name) {
        // 정품 계정 확인 (모장 조회, 비동기)
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            UUID id;
            String realName;
            if (Bukkit.getOnlineMode()) {
                PlayerProfile profile = Bukkit.createProfile(name);
                if (!profile.complete(false) || profile.getId() == null) {
                    reply(userId, "없는 마인크래프트 닉네임입니다. 철자를 확인해 주세요.");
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
                // 다른 디스코드 계정이 이미 등록한 닉네임이면 거절
                for (Map.Entry<String, String> e : links.entrySet()) {
                    if (!e.getKey().equals(userId) && e.getValue().equalsIgnoreCase(finalName)) {
                        reply(userId, "이미 다른 사람이 등록한 닉네임입니다. 관리자에게 문의해 주세요.");
                        return;
                    }
                }
                String previous = links.get(userId);
                UUID previousId = linkIds.get(userId);
                if (previous != null && previousId != null && !previousId.equals(uuid)) {
                    whitelist("remove", previous);
                }
                whitelist("add", finalName); // 바닐라 명령어로 (화이트리스트 목록에 닉네임까지 기록됨)
                links.put(userId, finalName);
                linkIds.put(userId, uuid);
                saveLinks();
                log.write("시스템/디스코드.log", FileLog.line("디스코드 " + discordName + "(" + userId + ")가 " + finalName
                        + " 화이트리스트 등록" + (previous != null && !previous.equalsIgnoreCase(finalName) ? " (이전 " + previous + " 해제)" : "")));
                reply(userId, previous != null && !previous.equalsIgnoreCase(finalName)
                        ? "화이트리스트를 새 닉네임으로 바꿨습니다. (이전 닉네임은 해제됨)"
                        : "화이트리스트에 등록됐습니다.");
            });
        });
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

    /** 채널에 "@사용자 내용" 답장 (닉네임은 적지 않음), reply-delete-seconds 뒤 지움 */
    private void reply(String userId, String text) {
        JsonObject body = new JsonObject();
        body.addProperty("content", "<@" + userId + "> " + text);
        JsonObject mentions = new JsonObject();
        JsonArray users = new JsonArray();
        users.add(userId);
        mentions.add("users", users);
        body.add("allowed_mentions", mentions);
        HttpRequest req = request("/channels/" + channelId + "/messages").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenAccept(r -> {
            if (r.statusCode() / 100 != 2) {
                plugin.getLogger().warning("디스코드 봇: 답장 실패 HTTP " + r.statusCode());
                return;
            }
            if (replyDeleteSeconds <= 0) return;
            try {
                String id = JsonParser.parseString(r.body()).getAsJsonObject().get("id").getAsString();
                timer.schedule(() -> deleteMessage(id), replyDeleteSeconds, TimeUnit.SECONDS);
            } catch (RuntimeException ignored) {
                // 지우기 실패는 무시
            }
        });
    }

    // ───────────────────────── 기록 ─────────────────────────

    private void loadLinks() {
        if (!linksFile.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(linksFile);
        var section = yaml.getConfigurationSection("links");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            String name = section.getString(key + ".name");
            String id = section.getString(key + ".uuid");
            if (name == null || id == null) continue;
            try {
                linkIds.put(key, UUID.fromString(id));
                links.put(key, name);
            } catch (IllegalArgumentException ignored) {
                // 잘못된 줄은 무시
            }
        }
    }

    private void saveLinks() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<String, String> e : links.entrySet()) {
            yaml.set("links." + e.getKey() + ".name", e.getValue());
            UUID id = linkIds.get(e.getKey());
            if (id != null) yaml.set("links." + e.getKey() + ".uuid", id.toString());
        }
        try {
            yaml.save(linksFile);
        } catch (IOException e) {
            plugin.getLogger().warning("discord-links.yml 저장 실패: " + e.getMessage());
        }
    }

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("[GSS] 디스코드 봇: " + (!running ? "꺼짐" : ready ? "연결됨 (" + botName + ")" : "연결 중")
                + ", 채널 " + (channelId.isEmpty() ? "(설정 안 됨)" : channelId) + ", 등록된 계정 " + links.size() + "명");
        return out;
    }

    /** 콘솔: 디스코드 계정 연결 해제 (닉네임 화이트리스트도 해제) */
    public void unlink(String nameOrId, Consumer<String> out) {
        String key = null;
        for (Map.Entry<String, String> e : links.entrySet()) {
            if (e.getKey().equals(nameOrId) || e.getValue().equalsIgnoreCase(nameOrId)) key = e.getKey();
        }
        if (key == null) {
            out.accept("[GSS] 디스코드로 등록된 기록이 없습니다: " + nameOrId);
            return;
        }
        String name = links.remove(key);
        linkIds.remove(key);
        whitelist("remove", name);
        saveLinks();
        out.accept("[GSS] " + name + " (디스코드 " + key + ") 연결 해제, 화이트리스트에서 뺌");
    }
}
