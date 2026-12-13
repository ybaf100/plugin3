package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 일차 일정 (1일차, 2일차, 3일차 ...).
 * - 1일차 시작 = 서버 오픈 시각 (server-state.open-at). 다음 일차는 day-length-hours 마다, 또는 일차마다 at 으로 직접 지정
 * - 일차마다: 경험치 배율(xp-multiplier, 다음에 바뀔 때까지 유지, 구슬·도전과제 보상 등 게임 안의 모든 경험치), 겉날개 해금(elytra: true)
 * - 월드보더 단계는 world-border.stages 의 day 로 연결 (WorldBorderFeature 가 dayStart 를 씀)
 * - 일차가 바뀌면 전체 공지 + logs/시스템/일차.log, 적용한 일차는 schedule.yml 에 저장 (재시작해도 다시 적용하지 않음)
 */
public final class ScheduleFeature implements Listener {

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private record Day(int number, ZonedDateTime at, Double xpMultiplier, boolean elytra) {
    }

    private final JavaPlugin plugin;
    private final FileLog log;
    private final ElytraFeature elytra;
    private final ZonedDateTime start;
    private final Duration dayLength;
    private final TreeMap<Integer, Day> days = new TreeMap<>();
    private final File dataFile;
    private final YamlConfiguration data;
    private final org.bukkit.NamespacedKey scaledKey;
    /** 경험치 배율 이벤트 (xp-boost): 이 시각부터 일차 배율 대신 boostMultiplier */
    private final ZonedDateTime boostFrom;
    private final double boostMultiplier;

    public ScheduleFeature(JavaPlugin plugin, FileLog log, ElytraFeature elytra) {
        this.plugin = plugin;
        this.log = log;
        this.elytra = elytra;
        var config = plugin.getConfig();
        this.start = parse(config.getString("server-state.open-at", ""), "server-state.open-at");
        this.dayLength = Duration.ofMinutes(Math.max(1, Math.round(config.getDouble("schedule.day-length-hours", 24) * 60)));
        for (Map<?, ?> raw : config.getMapList("schedule.days")) {
            if (!(raw.get("day") instanceof Number number) || number.intValue() < 1) continue;
            int n = number.intValue();
            Object at = raw.get("at");
            Object xp = raw.get("xp-multiplier");
            days.put(n, new Day(n, at == null ? null : parse(String.valueOf(at), "schedule.days " + n + "일차 at"),
                    xp instanceof Number x ? x.doubleValue() : null, Boolean.TRUE.equals(raw.get("elytra"))));
        }
        if (start == null) plugin.getLogger().warning("server-state.open-at 이 비어 있어 일차 일정(1일차·2일차 ...)이 꺼져 있습니다.");
        this.boostFrom = parse(config.getString("xp-boost.from", ""), "xp-boost.from");
        this.boostMultiplier = Math.max(0, config.getDouble("xp-boost.multiplier", 1.0));
        if (boostFrom != null && boostMultiplier != 1.0) {
            plugin.getLogger().info("경험치 배율 이벤트: " + boostFrom.format(INPUT) + "부터 " + trim(boostMultiplier) + "배");
        }
        this.scaledKey = new org.bukkit.NamespacedKey(plugin, "xp_scaled");
        this.dataFile = new File(plugin.getDataFolder(), "schedule.yml"); // data.yml 은 월드보더가 따로 씀
        this.data = YamlConfiguration.loadConfiguration(dataFile);
    }

    private ZonedDateTime parse(String raw, String what) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDateTime.parse(raw.trim(), INPUT).atZone(KOREA);
        } catch (DateTimeParseException e) {
            plugin.getLogger().warning(what + " 형식이 잘못됨 (예: 2026-12-20 20:00): " + raw);
            return null;
        }
    }

    public void start() {
        check();
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::check, 20L * 20, 20L * 20);
    }

    public boolean enabled() {
        return start != null;
    }

    /** 일차가 시작될 때 (일차, 바뀌는 것 목록). 서버가 꺼져 있다 켜지며 여러 일차를 한꺼번에 따라잡으면 마지막 일차만 */
    private java.util.function.BiConsumer<Integer, List<String>> onDayStart = (n, changes) -> { };

    public void setOnDayStart(java.util.function.BiConsumer<Integer, List<String>> listener) {
        this.onDayStart = listener;
    }

    /** n일차 시작 시각 (1일차 = 오픈 시각). 일정이 꺼져 있으면 null */
    public ZonedDateTime dayStart(int n) {
        if (start == null || n < 1) return null;
        Day day = days.get(n);
        if (day != null && day.at() != null) return day.at();
        return start.plus(dayLength.multipliedBy(n - 1L));
    }

    /** 마지막 일차 (일정·월드보더 단계에 나오는 가장 큰 일차) */
    private int lastDay() {
        int last = days.isEmpty() ? 1 : days.lastKey();
        for (Map<?, ?> raw : plugin.getConfig().getMapList("world-border.stages")) {
            if (raw.get("day") instanceof Number n) last = Math.max(last, n.intValue());
        }
        return last;
    }

    /** 지금 몇 일차인지 (오픈 전이거나 일정이 꺼져 있으면 0). 마지막 일차가 지나도 날짜는 계속 셈 */
    public int currentDay() {
        if (start == null) return 0;
        ZonedDateTime now = ZonedDateTime.now(KOREA);
        if (now.isBefore(start)) return 0;
        int day = 1;
        for (int n = 2; n <= lastDay(); n++) {
            ZonedDateTime at = dayStart(n);
            if (at != null && !now.isBefore(at)) day = n;
        }
        if (day == lastDay()) { // 마지막 일차 이후는 하루 길이로 계속 셈 (MOTD 용)
            ZonedDateTime base = dayStart(day);
            long extra = Duration.between(base, now).toMinutes() / Math.max(1, dayLength.toMinutes());
            day += (int) extra;
        }
        return day;
    }

    /** 다음 일차 번호 (일정에 정해진 일차가 더 없으면 0) */
    public int nextDay() {
        int day = currentDay();
        return day + 1 <= lastDay() ? day + 1 : 0;
    }

    /** 다음 일차까지 남은 시간 문구 */
    public String nextDayCountdown() {
        int next = nextDay();
        return next == 0 ? "-" : ServerStateFeature.countdown(dayStart(next));
    }

    /** 경험치 배율 이벤트 중인지 */
    public boolean boostActive() {
        return boostFrom != null && !ZonedDateTime.now(KOREA).isBefore(boostFrom);
    }

    /** 지금 경험치 배율 (이벤트 중이면 이벤트 배율, 아니면 지난 일차 중 마지막으로 정한 값, 없으면 1) */
    public double xpMultiplier() {
        if (boostActive()) return boostMultiplier;
        int day = currentDay();
        double multiplier = 1.0;
        for (Day d : days.values()) {
            if (d.number() <= Math.max(1, day) && d.xpMultiplier() != null) multiplier = d.xpMultiplier();
        }
        return day == 0 && start != null ? 1.0 : multiplier;
    }

    // ───────────────────────── 일차가 바뀔 때 ─────────────────────────

    private void check() {
        if (start == null) return;
        int day = Math.min(currentDay(), lastDay());
        int applied = data.getInt("schedule.applied-day", 0);
        if (applied > day) {
            // 테스트 때 기록이 남았거나 일정을 뒤로 미룸: 그대로 두면 그 일차까지의 변화(겉날개 해금 등)가 건너뛰어짐
            plugin.getLogger().warning("[일차] schedule.yml 에 " + applied + "일차까지 적용됐다고 기록돼 있지만 지금은 "
                    + day + "일차입니다. 지금 일차 기준으로 다시 맞춥니다.");
            applied = day;
            data.set("schedule.applied-day", day);
            try {
                data.save(dataFile);
            } catch (IOException e) {
                plugin.getLogger().warning("schedule.yml 저장 실패: " + e.getMessage());
            }
        }
        if (day <= applied) return;
        for (int n = applied + 1; n <= day; n++) apply(n, n == day);
        data.set("schedule.applied-day", day);
        try {
            data.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().warning("schedule.yml 저장 실패: " + e.getMessage());
        }
    }

    private void apply(int n, boolean announce) {
        Day day = days.get(n);
        List<String> changes = new ArrayList<>();
        if (day != null && day.elytra() && elytra != null && !elytra.isAllowed()) {
            elytra.setAllowed(true);
            changes.add("겉날개 해금");
        }
        if (day != null && day.xpMultiplier() != null) changes.add("경험치 " + trim(day.xpMultiplier()) + "배");
        plugin.getLogger().info("[일차] " + n + "일차 시작" + (changes.isEmpty() ? "" : " (" + String.join(", ", changes) + ")"));
        log.write("시스템/일차.log", FileLog.line(n + "일차 시작" + (changes.isEmpty() ? "" : " (" + String.join(", ", changes) + ")")));
        if (announce) {
            onDayStart.accept(n, List.copyOf(changes));
            plugin.getServer().broadcast(Component.text("[" + n + "일차] ", NamedTextColor.GOLD)
                    .append(Component.text(changes.isEmpty() ? n + "일차가 시작되었습니다" : String.join(" · ", changes), NamedTextColor.YELLOW)));
        }
    }

    private static String trim(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    // ───────────────────────── 경험치 배율 ─────────────────────────

    private static int scale(int amount, double multiplier) {
        double scaled = amount * multiplier;
        int whole = (int) Math.floor(scaled);
        if (ThreadLocalRandom.current().nextDouble() < scaled - whole) whole++; // 소수점은 확률로
        return whole;
    }

    /**
     * 경험치 구슬: 줍는 순간 구슬 값에 배율을 곱함 (몹·광석·제련·거래·낚시·번식·경험치 병 등 구슬로 오는 모든 경험치,
     * 수선(Mending)으로 쓰이는 양 포함). 같은 구슬은 한 번만 곱함.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOrb(com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent event) {
        double multiplier = xpMultiplier();
        if (multiplier == 1.0) return;
        org.bukkit.entity.ExperienceOrb orb = event.getExperienceOrb();
        var pdc = orb.getPersistentDataContainer();
        if (pdc.has(scaledKey, org.bukkit.persistence.PersistentDataType.BOOLEAN)) return;
        pdc.set(scaledKey, org.bukkit.persistence.PersistentDataType.BOOLEAN, true);
        orb.setExperience(Math.max(0, scale(orb.getExperience(), multiplier)));
    }

    /** 도전과제 보상 경험치 (구슬 없이 바로 들어옴): 보상에 배율만큼 더하거나 뺌 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(org.bukkit.event.player.PlayerAdvancementDoneEvent event) {
        double multiplier = xpMultiplier();
        if (multiplier == 1.0) return;
        int reward = rewardExperience(event.getAdvancement());
        if (reward <= 0) return;
        int extra = scale(reward, multiplier) - reward;
        if (extra == 0) return;
        org.bukkit.entity.Player player = event.getPlayer();
        player.getScheduler().run(plugin, task -> {
            if (player.isOnline()) player.giveExp(extra); // 보상이 들어간 뒤에
        }, null);
    }

    /** 도전과제의 보상 경험치 (API 에 없어서 서버 내부 값을 읽음, 실패하면 0) */
    private int rewardExperience(org.bukkit.advancement.Advancement advancement) {
        try {
            Object holder = advancement.getClass().getMethod("getHandle").invoke(advancement);
            Object value = holder.getClass().getMethod("value").invoke(holder);
            Object rewards = value.getClass().getMethod("rewards").invoke(value);
            return ((Number) rewards.getClass().getMethod("experience").invoke(rewards)).intValue();
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!rewardWarned) {
                rewardWarned = true;
                plugin.getLogger().warning("도전과제 보상 경험치를 읽지 못해 도전과제 경험치에는 배율이 적용되지 않습니다: " + e);
            }
            return 0;
        }
    }

    private boolean rewardWarned;

    // ───────────────────────── 상태 ─────────────────────────

    public List<String> status() {
        List<String> lines = new ArrayList<>();
        if (start == null) {
            lines.add("[GSS] 일차 일정: 꺼짐 (server-state.open-at 을 정하면 켜짐)");
            return lines;
        }
        int day = currentDay();
        lines.add("[GSS] 일차: " + (day == 0 ? "오픈 전" : day + "일차") + ", 경험치 배율 " + trim(xpMultiplier()) + "배"
                + (boostActive() ? " (경험치 이벤트, " + boostFrom.format(INPUT) + "부터)" : ""));
        for (int n = 1; n <= lastDay(); n++) {
            Day d = days.get(n);
            List<String> what = new ArrayList<>();
            if (d != null && d.xpMultiplier() != null) what.add("경험치 " + trim(d.xpMultiplier()) + "배");
            if (d != null && d.elytra()) what.add("겉날개 해금");
            lines.add("  " + n + "일차 " + dayStart(n).format(INPUT) + (what.isEmpty() ? "" : " - " + String.join(", ", what)));
        }
        return lines;
    }
}
