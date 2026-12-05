package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 오버월드 월드보더 단계 (네더/엔드는 제한 없음).
 * - config 의 단계별 시각(한국시간, "yyyy-MM-dd HH:mm")이 되면 자동으로 다음 단계 크기로 넓어짐 (기본 10분에 걸쳐)
 * - 서버가 꺼져 있는 동안 시각이 지났다면 켜질 때 넓어짐
 * - 적용한 단계는 data.yml 에 저장. 벽은 넓어지기만 하고 줄어들지 않음
 */
public final class WorldBorderFeature {

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 단계 하나: 크기(한 변 길이)와 시작 시각 (null = 처음부터), byDay = config 에서 day: 로 일차에 연결한 단계 */
    public record Stage(int number, double size, ZonedDateTime at, boolean byDay) {
    }

    private final JavaPlugin plugin;
    private final FileLog log;
    private final List<Stage> stages = new ArrayList<>();
    private final double centerX;
    private final double centerZ;
    private final long expandTicks;
    private final File dataFile;
    private final YamlConfiguration data;
    /** 보더가 넓어질 때 (이전 단계 크기, 새 크기) */
    private java.util.function.BiConsumer<Double, Double> onExpand = (from, to) -> { };

    public void setOnExpand(java.util.function.BiConsumer<Double, Double> listener) {
        this.onExpand = listener;
    }

    /** 단계가 바뀌어 넓어지기 시작할 때 (새 단계, 안내 글 "5000x5000 → 7500x7500 (10분에 걸쳐 넓어짐)") */
    private java.util.function.BiConsumer<Stage, String> onStageChange = (stage, text) -> { };

    public void setOnStageChange(java.util.function.BiConsumer<Stage, String> listener) {
        this.onStageChange = listener;
    }

    /** 그 시각에 적용돼 있는 단계 */
    public Stage stageInEffect(ZonedDateTime t) {
        Stage found = null;
        for (Stage stage : stages) if (stage.at() == null || !stage.at().isAfter(t)) found = stage;
        return found;
    }

    /** 일차가 시작될 때 바뀌는 월드보더 (바뀌지 않으면 null). 첫날(previous == null)은 지금 크기 */
    public String dayChange(ZonedDateTime dayStart, ZonedDateTime previousDayStart) {
        Stage now = stageInEffect(dayStart);
        if (now == null) return null;
        if (previousDayStart == null) return "월드보더 " + format(now.size());
        Stage before = stageInEffect(previousDayStart);
        if (before == null || before.number() == now.number()) return null;
        return "월드보더 " + growText(before.size(), now.size(), expandTicks);
    }

    private static String growText(double from, double to, long ticks) {
        return format(from) + " → " + format(to) + (ticks > 0 ? " (" + duration(ticks) + "에 걸쳐 넓어짐)" : "");
    }

    public WorldBorderFeature(JavaPlugin plugin, FileLog log, ScheduleFeature schedule) {
        this.plugin = plugin;
        this.log = log;
        var config = plugin.getConfig();
        this.centerX = config.getDouble("world-border.center-x", 0);
        this.centerZ = config.getDouble("world-border.center-z", 0);
        this.expandTicks = Math.max(0, Math.round(config.getDouble("world-border.expand-minutes", 10) * 60 * 20));
        int number = 0;
        for (Map<?, ?> raw : config.getMapList("world-border.stages")) {
            number++;
            Object sizeValue = raw.get("size");
            if (!(sizeValue instanceof Number size) || size.doubleValue() <= 0) {
                plugin.getLogger().warning("[월드보더] " + number + "단계 size 가 잘못됨: " + sizeValue);
                continue;
            }
            Object atValue = raw.get("at");
            ZonedDateTime at = null;
            if (raw.get("day") instanceof Number day) {
                // 일차로 지정: 1일차 = 처음부터, n일차 = 그 일차 시작 시각
                if (day.intValue() > 1) {
                    at = schedule == null ? null : schedule.dayStart(day.intValue());
                    if (at == null) {
                        plugin.getLogger().warning("[월드보더] " + number + "단계는 " + day + "일차에 열리는데 일차 일정이 꺼져 있어 열리지 않습니다 (server-state.open-at 을 정하세요)");
                        at = ZonedDateTime.of(9999, 1, 1, 0, 0, 0, 0, KOREA);
                    }
                }
            } else if (atValue != null && !String.valueOf(atValue).isBlank()) {
                try {
                    at = LocalDateTime.parse(String.valueOf(atValue).trim(), FORMAT).atZone(KOREA);
                } catch (DateTimeParseException e) {
                    plugin.getLogger().warning("[월드보더] " + number + "단계 시각 형식이 잘못됨 (예: 2026-10-22 16:30): " + atValue);
                    continue;
                }
            }
            stages.add(new Stage(number, size.doubleValue(), at, raw.get("day") instanceof Number));
        }
        this.dataFile = new File(plugin.getDataFolder(), "data.yml");
        this.data = YamlConfiguration.loadConfiguration(dataFile);
    }

    public void start() {
        if (stages.isEmpty()) {
            plugin.getLogger().warning("[월드보더] 단계가 없어 월드보더를 적용하지 않습니다.");
            return;
        }
        check();
        // 20초마다 시각 확인
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> check(), 20L * 20, 20L * 20);
    }

    private World overworld() {
        for (World world : plugin.getServer().getWorlds()) {
            if (world.getEnvironment() == World.Environment.NORMAL) return world;
        }
        return null;
    }

    /** 지금 시각 기준으로 적용되어야 하는 단계 (시각이 지난 마지막 단계) */
    public Stage targetStage() {
        ZonedDateTime now = ZonedDateTime.now(KOREA);
        Stage target = null;
        for (Stage stage : stages) {
            if (stage.at() == null || !now.isBefore(stage.at())) target = stage;
        }
        return target;
    }

    /** 다음에 열릴 단계 (없으면 null) */
    public Stage nextStage() {
        ZonedDateTime now = ZonedDateTime.now(KOREA);
        for (Stage stage : stages) {
            if (stage.at() != null && now.isBefore(stage.at())) return stage;
        }
        return null;
    }

    public int appliedStage() {
        return data.getInt("world-border.applied-stage", 0);
    }

    private void check() {
        check(expandTicks);
    }

    private void check(long expandTicks) {
        World world = overworld();
        Stage target = targetStage();
        if (world == null || target == null) return;
        WorldBorder border = world.getWorldBorder();
        // 보더가 움직일 때 화면 가장자리가 빨갛게 되는 경고 끄기 (가까이 다가갔을 때 경고 거리는 그대로)
        if (border.getWarningTimeTicks() != 0) border.setWarningTimeTicks(0);
        int applied = appliedStage();
        if (applied > 0 && border.getSize() >= 59_000_000) {
            // 월드 폴더를 지우고 새로 만들었는데 data.yml 은 예전 것: 보더가 기본값(거의 무한)이라 그대로 두면 벽이 없음
            plugin.getLogger().warning("[월드보더] 월드보더가 한 번도 설정되지 않은 새 월드입니다 (data.yml 에는 " + applied
                    + "단계로 기록돼 있음). 지금 단계를 처음부터 다시 적용합니다.");
            applied = 0;
        }

        if (applied == 0) {
            // 처음 설정: 바로 그 크기로
            border.setCenter(centerX, centerZ);
            border.setSize(target.size());
            save(target.number());
            plugin.getLogger().info("[월드보더] " + target.number() + "단계 적용: " + format(target.size()));
            log.write("시스템/월드보더.log", "[" + now() + "] " + target.number() + "단계 적용 (" + format(target.size()) + ")");
            return;
        }
        if (target.number() <= applied) return; // 이미 적용됨 (줄어들지 않음)

        double from = border.getSize();
        double previousStageSize = from;
        for (Stage stage : stages) if (stage.number() == applied) previousStageSize = stage.size();
        border.setCenter(centerX, centerZ);
        if (expandTicks > 0) border.changeSize(target.size(), expandTicks);
        else border.setSize(target.size());
        save(target.number());

        String duration = duration(expandTicks);
        plugin.getServer().broadcast(Component.text("[월드보더] ", NamedTextColor.GOLD)
                .append(Component.text(target.number() + "단계로 넓어집니다: " + format(from) + " → " + format(target.size())
                        + (expandTicks > 0 ? " (" + duration + "에 걸쳐)" : ""), NamedTextColor.YELLOW)));
        log.write("시스템/월드보더.log", "[" + now() + "] " + target.number() + "단계로 확장 시작 ("
                + format(from) + " -> " + format(target.size()) + ", " + duration + ")");
        onExpand.accept(previousStageSize, target.size());
        onStageChange.accept(target, growText(from, target.size(), expandTicks));
    }

    /**
     * 콘솔 gss border expand: 정해진 단계보다 더 넓히기. config.yml 의 world-border.stages 에 새 단계(지금 시각)를 추가하고 바로 넓힘.
     * 원목·유황 등 "보더 안에 있는지" 조건과 소진 재료 복구도 넓어진 보더 기준으로 다시 판단됨.
     */
    public void expand(double size, Double minutes, java.util.function.Consumer<String> out) {
        double largest = 0;
        for (Stage stage : stages) largest = Math.max(largest, stage.size());
        if (size <= largest) {
            out.accept("[GSS] 새 크기는 지금 정해진 가장 큰 단계(" + format(largest) + ")보다 커야 합니다.");
            return;
        }
        if (size > 59_999_968) {
            out.accept("[GSS] 너무 큽니다 (최대 59999968).");
            return;
        }
        ZonedDateTime now = ZonedDateTime.now(KOREA).withSecond(0).withNano(0);
        int number = stages.isEmpty() ? 1 : stages.get(stages.size() - 1).number() + 1;
        stages.add(new Stage(number, size, now, false));
        // config.yml 에도 저장 (재시작해도 유지)
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<?, ?> raw : plugin.getConfig().getMapList("world-border.stages")) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
            raw.forEach((k, v) -> copy.put(String.valueOf(k), v));
            list.add(copy);
        }
        Map<String, Object> added = new java.util.LinkedHashMap<>();
        added.put("size", (int) Math.round(size));
        added.put("at", now.format(FORMAT));
        list.add(added);
        plugin.getConfig().set("world-border.stages", list);
        plugin.saveConfig();
        long ticks = minutes == null ? expandTicks : Math.max(0, Math.round(minutes * 60 * 20));
        out.accept("[GSS] " + number + "단계 추가: " + format(size) + " (config.yml 에 저장됨), " + duration(ticks) + "에 걸쳐 넓힙니다");
        check(ticks);
    }

    private void save(int stage) {
        data.set("world-border.applied-stage", stage);
        try {
            data.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().warning("[월드보더] data.yml 저장 실패: " + e.getMessage());
        }
    }

    private static String now() {
        return ZonedDateTime.now(KOREA).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private static String duration(long ticks) {
        long seconds = Math.round(ticks / 20.0);
        if (seconds < 60) return seconds + "초";
        long minutes = seconds / 60, rest = seconds % 60;
        return rest == 0 ? minutes + "분" : minutes + "분 " + rest + "초";
    }

    public static String format(double size) {
        long rounded = Math.round(size);
        return rounded + "x" + rounded;
    }

    /** 콘솔 상태 표시용 */
    public List<String> status() {
        List<String> lines = new ArrayList<>();
        World world = overworld();
        lines.add("[GSS] 월드보더 현재 크기: " + (world == null ? "?" : format(world.getWorldBorder().getSize()))
                + " (적용된 단계: " + appliedStage() + ")");
        for (Stage stage : stages) {
            lines.add("  " + stage.number() + "단계 " + format(stage.size()) + " - "
                    + (stage.at() == null ? "처음부터" : stage.at().format(FORMAT) + " (한국시간)"));
        }
        Stage next = nextStage();
        lines.add(next == null ? "  다음 단계 없음" : "  다음: " + next.number() + "단계 " + next.at().format(FORMAT));
        return lines;
    }
}
