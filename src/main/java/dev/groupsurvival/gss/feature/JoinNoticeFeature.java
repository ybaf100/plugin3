package dev.groupsurvival.gss.feature;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 접속 공지. GitHub Gist 의 내용을 받아와 접속할 때 보여 줌 (받아오지 못하면 마지막으로 받은 내용 → 설정의 기본 공지).
 *
 * 공지 형식 (한 줄씩):
 *   일반 줄          → 채팅 (& 색 코드)
 *   [title] 내용     → 화면 가운데 제목
 *   [subtitle] 내용  → 제목 아래 부제목
 *   # 으로 시작      → 메모 (무시)
 *   %day_text%       → "2일차" (오픈 전이면 "오픈 전"), %day% → 숫자
 */
public final class JoinNoticeFeature implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final Pattern GIST_PAGE = Pattern.compile("^https?://gist\\.github\\.com/([^/]+)/([0-9a-fA-F]+)/?$");

    private final JavaPlugin plugin;
    private final ScheduleFeature schedule;
    private final String gistUrl;
    private final long delayTicks;
    private final File cacheFile;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private volatile List<String> lines;
    private volatile String source = "기본 공지 (config)";
    /** 제목을 띄우지 않을 플레이어 (인증 전: 인증 안내 제목을 덮지 않게) */
    private java.util.function.Predicate<Player> skipTitle = player -> false;

    public void setSkipTitle(java.util.function.Predicate<Player> skipTitle) {
        this.skipTitle = skipTitle;
    }

    public JoinNoticeFeature(JavaPlugin plugin, ScheduleFeature schedule) {
        this.plugin = plugin;
        this.schedule = schedule;
        var config = plugin.getConfig();
        this.gistUrl = rawUrl(config.getString("join-notice.gist-url", "").trim());
        this.delayTicks = Math.max(0, config.getLong("join-notice.delay-ticks", 20));
        this.cacheFile = new File(plugin.getDataFolder(), "join-notice-cache.txt");
        this.lines = split(config.getString("join-notice.default", ""));
        if (cacheFile.exists()) {
            try {
                lines = split(Files.readString(cacheFile.toPath(), StandardCharsets.UTF_8));
                source = "Gist (지난번에 받아 둔 내용)";
            } catch (IOException ignored) {
                // 기본 공지 사용
            }
        }
        if (!gistUrl.isEmpty()) {
            long refresh = Math.max(1, config.getLong("join-notice.refresh-minutes", 10)) * 60 * 20;
            plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, () -> fetch(null), 20L, refresh);
        }
    }

    /** gist 페이지 주소면 원본(raw) 주소로 바꿈 */
    static String rawUrl(String url) {
        if (url.isEmpty()) return "";
        Matcher m = GIST_PAGE.matcher(url);
        if (m.matches()) return "https://gist.githubusercontent.com/" + m.group(1) + "/" + m.group(2) + "/raw";
        return url;
    }

    private static List<String> split(String text) {
        List<String> result = new ArrayList<>();
        if (text == null) return result;
        for (String line : text.replace("\r", "").split("\n", -1)) result.add(line);
        while (!result.isEmpty() && result.get(result.size() - 1).isBlank()) result.remove(result.size() - 1); // 끝 빈 줄 정리
        return result;
    }

    /** Gist 에서 다시 받아오기 (out 이 있으면 결과를 알려 줌) */
    public void fetch(Consumer<String> out) {
        if (gistUrl.isEmpty()) {
            if (out != null) out.accept("[GSS] join-notice.gist-url 이 비어 있어 기본 공지를 씁니다.");
            return;
        }
        String url = gistUrl + (gistUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis(); // 캐시 피하기
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                .header("User-Agent", "GroupSurvivalSystem").GET().build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).whenComplete((response, error) -> {
            if (error != null || response.statusCode() != 200) {
                String why = error != null ? error.toString() : "HTTP " + response.statusCode();
                plugin.getLogger().warning("접속 공지(Gist)를 받아오지 못했습니다: " + why + " → " + source + " 사용");
                if (out != null) out.accept("[GSS] 공지를 받아오지 못했습니다: " + why);
                return;
            }
            lines = split(response.body());
            source = "Gist";
            try {
                Files.writeString(cacheFile.toPath(), response.body(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // 캐시 저장 실패는 무시
            }
            if (out != null) out.accept("[GSS] 공지를 다시 받아왔습니다 (" + lines.size() + "줄)");
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        player.getScheduler().runDelayed(plugin, task -> {
            if (player.isOnline()) show(player);
        }, null, Math.max(1, delayTicks));
    }

    public void show(Player player) {
        Component title = null, subtitle = null;
        for (String raw : lines) {
            String line = apply(raw);
            if (line.startsWith("#")) continue;
            if (line.startsWith("[title]")) {
                title = LEGACY.deserialize(line.substring(7).trim());
            } else if (line.startsWith("[subtitle]")) {
                subtitle = LEGACY.deserialize(line.substring(10).trim());
            } else {
                player.sendMessage(line.isEmpty() ? Component.text(" ") : LEGACY.deserialize(line));
            }
        }
        if ((title != null || subtitle != null) && !skipTitle.test(player)) {
            player.showTitle(Title.title(title == null ? Component.empty() : title, subtitle == null ? Component.empty() : subtitle,
                    Title.Times.times(Duration.ofMillis(500), Duration.ofSeconds(4), Duration.ofSeconds(1))));
        }
    }

    private String apply(String line) {
        int day = schedule == null ? 0 : schedule.currentDay();
        return line.replace("%day_text%", day == 0 ? "오픈 전" : day + "일차").replace("%day%", String.valueOf(day));
    }

    public List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("[GSS] 접속 공지: " + source + (gistUrl.isEmpty() ? "" : " (주소: " + gistUrl + ")") + ", " + lines.size() + "줄");
        for (String line : lines) out.add("  | " + line);
        return out;
    }
}
