package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 디스코드 봇 DM 으로 받는 피드백·버그 제보 (익명).
 * - 보낸 사람은 디스코드 ID 를 그대로 저장하지 않고, 이 서버만의 무작위 소금을 섞은 해시(보낸 사람 표시)로만 저장
 *   → 콘솔·감시 앱·파일 어디에도 누가 보냈는지 나오지 않음. 같은 사람인지(차단용)만 알 수 있음
 * - 차단: gss feedback block <번호> → 그 글을 보낸 사람의 피드백을 더 받지 않음 (누군지는 몰라도 됨)
 *   닉네임(화이트리스트 등록한 디스코드 계정)이나 디스코드 ID 로도 차단 가능
 * - 저장: feedback.yml (최근 max-stored 개), logs/시스템/피드백.log (보낸 사람 없이 내용만)
 * - 감시 앱: GET /feedback?after=<번호> (MonitorFeature)
 */
public final class FeedbackFeature {

    /** 피드백 하나. author = 보낸 사람 표시(해시), 밖으로 내보내지 않음 */
    public record Item(long id, long time, String kind, String text, String author) {
        public boolean bug() {
            return "bug".equals(kind);
        }
    }

    public enum Result { ACCEPTED, BLOCKED, EMPTY, DISABLED }

    private static FeedbackFeature current;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("M/d HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final JavaPlugin plugin;
    private final FileLog log;
    private final File file;
    private final Map<Long, Item> items = new LinkedHashMap<>();
    private final Set<String> blocked = new HashSet<>();
    private long nextId = 1;
    private String salt = "";
    private volatile boolean enabled;
    private volatile int maxLength;
    private volatile int maxStored;

    public FeedbackFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        this.file = new File(plugin.getDataFolder(), "feedback.yml");
        configure(plugin.getConfig().getConfigurationSection("feedback"));
        load();
        current = this;
    }

    public static FeedbackFeature current() {
        return current;
    }

    /** config.yml 의 feedback 부분 (gss discord reload 때도 다시 읽음) */
    public void configure(ConfigurationSection c) {
        if (c == null) c = new YamlConfiguration();
        enabled = c.getBoolean("enabled", true);
        maxLength = Math.max(50, c.getInt("max-length", 1500));
        maxStored = Math.max(10, c.getInt("max-stored", 500));
    }

    public boolean enabled() {
        return enabled;
    }

    /** 버그 제보로 볼 첫 낱말 */
    static boolean looksLikeBug(String text) {
        String t = text.strip().toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("버그") || t.startsWith("[버그") || t.startsWith("bug") || t.startsWith("[bug") || t.startsWith("오류");
    }

    /** DM 하나 받기. 디스코드 스레드에서 불러도 됨 */
    public synchronized Result submit(String discordId, String text) {
        if (!enabled) return Result.DISABLED;
        String author = authorOf(discordId);
        if (blocked.contains(author)) return Result.BLOCKED;
        String body = text == null ? "" : text.strip();
        if (body.isEmpty()) return Result.EMPTY;
        if (body.length() > maxLength) body = body.substring(0, maxLength) + "…";
        Item item = new Item(nextId++, System.currentTimeMillis(), looksLikeBug(body) ? "bug" : "feedback", body, author);
        items.put(item.id(), item);
        while (items.size() > maxStored) items.remove(items.keySet().iterator().next());
        save();
        log.write("시스템/피드백.log", FileLog.line("#" + item.id() + " " + label(item) + " " + body.replace("\n", " / ")));
        return Result.ACCEPTED;
    }

    /** 마지막 피드백 번호 (없으면 0) */
    public synchronized long latestId() {
        return nextId - 1;
    }

    /** after 번호보다 뒤의 피드백 (오래된 것부터, 최대 limit 개 = 가장 최근 limit 개) */
    public synchronized List<Item> since(long after, int limit) {
        List<Item> out = new ArrayList<>();
        for (Item i : items.values()) if (i.id() > after) out.add(i);
        return out.size() > limit ? new ArrayList<>(out.subList(out.size() - limit, out.size())) : out;
    }

    // ───────────────────────── 콘솔 ─────────────────────────

    public synchronized void command(String[] args, Consumer<String> out) {
        String sub = args.length >= 2 ? args[1].toLowerCase(java.util.Locale.ROOT) : "";
        switch (sub) {
            case "block", "unblock" -> {
                String raw = args.length >= 3 ? args[2] : "";
                String author = targetAuthor(raw);
                if (author == null) {
                    out.accept("[GSS] 사용법: gss feedback " + sub + " <피드백 번호 | 마인크래프트 닉네임 | 디스코드 ID>  (gss feedback 로 번호 확인)");
                    return;
                }
                String who = raw.matches("#?\\d{1,9}") ? "#" + raw.replace("#", "") + " 을 보낸 사람" : raw;
                if (sub.equals("block")) {
                    boolean added = blocked.add(author);
                    out.accept("[GSS] " + who + "의 피드백을 " + (added ? "차단했습니다." : "이미 차단해 두었습니다.")
                            + " (지금 저장된 그 사람 글 " + countBy(author) + "개, 풀기: gss feedback unblock " + raw + ")");
                } else {
                    out.accept(blocked.remove(author) ? "[GSS] " + who + "의 피드백 차단을 풀었습니다." : "[GSS] " + who + "은(는) 차단돼 있지 않습니다.");
                }
                save();
            }
            case "on", "off" -> {
                enabled = sub.equals("on");
                plugin.getConfig().set("feedback.enabled", enabled);
                plugin.saveConfig();
                out.accept("[GSS] 피드백 받기를 " + (enabled ? "켰습니다." : "껐습니다. DM 을 보내면 \"지금은 피드백을 받지 않습니다\" 라고 답합니다."));
            }
            case "delete" -> {
                Item item = args.length >= 3 ? find(args[2]) : null;
                if (item == null) {
                    out.accept("[GSS] 번호를 확인하세요: gss feedback delete <번호>");
                    return;
                }
                items.remove(item.id());
                save();
                out.accept("[GSS] #" + item.id() + " 피드백을 지웠습니다 (감시 앱에 이미 받은 것은 남아 있을 수 있음).");
            }
            default -> {
                int n = 10;
                if (args.length >= 2) {
                    try {
                        n = Math.max(1, Integer.parseInt(args[1]));
                    } catch (NumberFormatException e) {
                        out.accept("[GSS] 사용법: gss feedback [개수] | block <번호|닉네임|디스코드ID> | unblock <…> | delete <번호> | on | off");
                        return;
                    }
                }
                out.accept("[GSS] 피드백 " + (enabled ? "받는 중" : "꺼짐 (feedback.enabled)") + " · 저장 " + items.size()
                        + "개 · 차단 " + blocked.size() + "명 (보낸 사람은 익명)");
                List<Item> recent = since(0, n);
                if (recent.isEmpty()) out.accept("  아직 없음 (디스코드에서 봇에게 DM 을 보내면 여기로 옴)");
                for (Item i : recent) {
                    out.accept("  #" + i.id() + " " + TIME.format(Instant.ofEpochMilli(i.time())) + " " + label(i)
                            + (blocked.contains(i.author()) ? " (차단됨)" : "") + " " + i.text().replace("\n", " / "));
                }
                out.accept("  차단: gss feedback block <번호|닉네임|디스코드ID> · 풀기: unblock <같은 것> · 지우기: delete <번호> · 전체 끄기/켜기: off / on");
            }
        }
    }

    private static String label(Item i) {
        return i.bug() ? "[버그]" : "[피드백]";
    }

    private Item find(String raw) {
        try {
            return items.get(Long.parseLong(raw.replace("#", "").trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 피드백 번호 → 그 글의 보낸 사람, 디스코드 ID → 그 사람, 닉네임 → 그 닉네임을 등록한 디스코드 계정 */
    private String targetAuthor(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        if (t.matches("#?\\d{1,9}")) {
            Item item = find(t);
            return item == null ? null : item.author();
        }
        if (t.matches("\\d{15,25}")) return authorOf(t);
        DiscordWhitelistFeature discord = DiscordWhitelistFeature.current();
        String id = discord == null ? null : discord.discordIdOf(t);
        return id == null ? null : authorOf(id);
    }

    private long countBy(String author) {
        return items.values().stream().filter(i -> i.author().equals(author)).count();
    }

    // ───────────────────────── 저장 ─────────────────────────

    private String authorOf(String discordId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes(StandardCharsets.UTF_8));
            md.update(discordId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest(), 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void load() {
        YamlConfiguration yaml = file.exists() ? YamlConfiguration.loadConfiguration(file) : new YamlConfiguration();
        salt = yaml.getString("salt", "");
        if (salt.isEmpty()) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            salt = HexFormat.of().formatHex(b);
        }
        nextId = Math.max(1, yaml.getLong("next-id", 1));
        blocked.addAll(yaml.getStringList("blocked"));
        ConfigurationSection sec = yaml.getConfigurationSection("items");
        if (sec != null) for (String key : sec.getKeys(false)) {
            try {
                long id = Long.parseLong(key);
                items.put(id, new Item(id, sec.getLong(key + ".time"), sec.getString(key + ".kind", "feedback"),
                        sec.getString(key + ".text", ""), sec.getString(key + ".author", "")));
                nextId = Math.max(nextId, id + 1);
            } catch (NumberFormatException ignored) {
                // 잘못된 줄은 건너뜀
            }
        }
        if (!file.exists()) save();
    }

    private void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of("디스코드 DM 피드백 (보낸 사람은 해시로만 저장 = 익명). 콘솔 gss feedback 로 보고 관리하세요.",
                "salt 를 지우면 차단 목록이 맞지 않게 됩니다."));
        yaml.set("salt", salt);
        yaml.set("next-id", nextId);
        yaml.set("blocked", new ArrayList<>(blocked));
        for (Item i : items.values()) {
            String k = "items." + i.id();
            yaml.set(k + ".time", i.time());
            yaml.set(k + ".kind", i.kind());
            yaml.set(k + ".text", i.text());
            yaml.set(k + ".author", i.author());
        }
        try {
            yaml.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("feedback.yml 저장 실패: " + e.getMessage());
        }
    }
}
