package dev.groupsurvival.gss.upgrade;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 맵에서 다 떨어진(소진된) 강화 재료 목록.
 * - 소진된 재료는 각 강화의 alternatives 에 정한 대체 재료로 바뀜
 * - 관리자가 콘솔에서 표시 (gss exhausted add|remove|list), 또는 LootSources 가 출처 상자가 다 열린 것을 감지
 * - linked: A 가 소진되면 B 도 소진된 것으로 봄 (예: 바다의 심장 → 전달체)
 * - sources: 재료가 나오는 구조물. 소진 처리한 뒤 월드보더가 넓어져 새 지역(소진 처리 때의 판단 범위 밖)에서
 *   그 구조물이 발견되면 자동으로 소진 해제 (원래 재료로 돌아감). 출처가 없는 재료는 직접 확인해야 함
 */
public final class Exhaustion {

    private static final Set<String> items = ConcurrentHashMap.newKeySet();
    private static final Map<String, String> linked = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> sources = new ConcurrentHashMap<>();
    /** 소진 처리할 때의 판단 범위 절반 (이 거리 밖에서 출처 구조물이 발견되면 복구) */
    private static final Map<String, Double> since = new ConcurrentHashMap<>();
    private static java.util.function.Consumer<String> reporter = message -> { };
    private static JavaPlugin plugin;

    private Exhaustion() {
    }

    /** 재료 키 정규화: 아이템은 대문자, 묶음(#...)은 소문자 */
    public static String normalize(String key) {
        String trimmed = key.trim();
        return trimmed.startsWith("#") ? trimmed.toLowerCase(Locale.ROOT) : trimmed.toUpperCase(Locale.ROOT);
    }

    public static void load(JavaPlugin owner) {
        plugin = owner;
        items.clear();
        linked.clear();
        sources.clear();
        since.clear();
        for (String key : owner.getConfig().getStringList("exhaustion.items")) items.add(normalize(key));
        ConfigurationSection sourceSection = owner.getConfig().getConfigurationSection("exhaustion.sources");
        if (sourceSection != null) {
            for (String key : sourceSection.getKeys(false)) {
                List<String> list = sourceSection.isList(key) ? sourceSection.getStringList(key) : List.of(sourceSection.getString(key, ""));
                List<String> clean = new ArrayList<>();
                for (String s : list) if (!s.isBlank()) clean.add(s.trim().toLowerCase(Locale.ROOT).replace("minecraft:", ""));
                if (!clean.isEmpty()) sources.put(normalize(key), clean);
            }
        }
        ConfigurationSection sinceSection = owner.getConfig().getConfigurationSection("exhaustion.since");
        if (sinceSection != null) for (String key : sinceSection.getKeys(false)) since.put(normalize(key), sinceSection.getDouble(key));
        ConfigurationSection section = owner.getConfig().getConfigurationSection("exhaustion.linked");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                String source = section.getString(key);
                if (source != null) linked.put(normalize(key), normalize(source));
            }
        }
    }

    public static boolean isExhausted(String key) {
        String k = normalize(key);
        if (items.contains(k)) return true;
        String source = linked.get(k);
        return source != null && items.contains(source);
    }

    /** 콘솔·소진.log 로 알림 */
    public static void report(String line) {
        reporter.accept(line);
    }

    public static void setReporter(java.util.function.Consumer<String> out) {
        reporter = out;
    }

    /** 이 구조물이 어떤 재료의 출처인지 (BorderLogFeature 가 위치를 기록할지) */
    public static boolean isSource(String structureKey) {
        for (List<String> patterns : sources.values()) {
            for (String pattern : patterns) if (dev.groupsurvival.gss.feature.BorderLogFeature.matches(pattern, structureKey)) return true;
        }
        return false;
    }

    private static double sinceOf(String key) {
        Double value = since.get(key);
        return value != null ? value : dev.groupsurvival.gss.feature.BorderLogFeature.baseHalf();
    }

    /**
     * 소진된 재료가 다시 생겼는지 확인: 소진 처리 때의 판단 범위 밖 ~ 지금 판단 범위 안에서 출처 구조물이 발견됐으면 소진 해제.
     * 결과는 reporter(콘솔·로그)로 알림. 돌려주는 값: 알림 문장들
     */
    public static synchronized List<String> recheck(String why) {
        List<String> out = new ArrayList<>();
        double now = dev.groupsurvival.gss.feature.BorderLogFeature.judgeHalf();
        for (String item : new TreeSet<>(items)) {
            List<String> patterns = sources.get(item);
            if (patterns == null) continue;
            double from = sinceOf(item);
            if (now <= from) continue; // 소진 처리 뒤 보더가 넓어지지 않음
            for (String pattern : patterns) {
                double hit = -1;
                for (double d : dev.groupsurvival.gss.feature.BorderLogFeature.structureDistances(pattern)) {
                    if (d >= from && d < now) {
                        hit = d;
                        break;
                    }
                }
                if (hit < 0) continue;
                items.remove(item);
                since.remove(item);
                out.add("[소진 복구] " + item + ": 넓어진 지역에서 " + pattern + " 발견 (보더 중심에서 " + Math.round(hit)
                        + "블록) → 원래 재료로 돌아갑니다 (" + why + ")");
                break;
            }
        }
        if (!out.isEmpty()) save();
        out.forEach(reporter);
        return out;
    }

    /** 소진 처리됐지만 아직 복구되지 않은 재료 상태 (보더가 넓어졌을 때 알림용) */
    public static List<String> pendingReport() {
        List<String> out = new ArrayList<>();
        double now = dev.groupsurvival.gss.feature.BorderLogFeature.judgeHalf();
        for (String item : new TreeSet<>(items)) {
            List<String> patterns = sources.get(item);
            if (patterns == null) {
                out.add("[소진 확인 필요] " + item + ": 출처 구조물이 정해지지 않아 자동 확인이 안 됩니다. 새 지역에 다시 있으면 gss exhausted remove " + item);
            } else if (now > sinceOf(item)) {
                out.add("[소진 유지] " + item + ": 넓어진 지역에서 아직 " + String.join("/", patterns)
                        + " 이(가) 발견되지 않았습니다. 새 지역 청크가 생성되면(Chunky 미리 생성 권장) 자동으로 다시 확인합니다");
            }
        }
        return out;
    }

    public static boolean add(String key) {
        since.put(normalize(key), dev.groupsurvival.gss.feature.BorderLogFeature.judgeHalf());
        boolean changed = items.add(normalize(key));
        if (changed) save();
        return changed;
    }

    public static boolean remove(String key) {
        since.remove(normalize(key));
        boolean changed = items.remove(normalize(key));
        if (changed) save();
        return changed;
    }

    public static List<String> list() {
        List<String> result = new ArrayList<>();
        for (String item : new TreeSet<>(items)) {
            List<String> patterns = sources.get(item);
            result.add(item + " (소진 때 범위 " + Math.round(sinceOf(item) * 2) + "×" + Math.round(sinceOf(item) * 2)
                    + (patterns == null ? ", 자동 복구 없음" : ", 출처 " + String.join("/", patterns)) + ")");
        }
        for (Map.Entry<String, String> entry : linked.entrySet()) {
            if (items.contains(entry.getValue())) result.add(entry.getKey() + " (" + entry.getValue() + " 소진으로 함께)");
        }
        return result;
    }

    private static void save() {
        if (plugin == null) return;
        plugin.getConfig().set("exhaustion.items", new ArrayList<>(new TreeSet<>(items)));
        plugin.getConfig().set("exhaustion.since", null);
        for (String item : items) if (since.containsKey(item)) plugin.getConfig().set("exhaustion.since." + item, Math.round(since.get(item)));
        plugin.saveConfig();
    }
}
