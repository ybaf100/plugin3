package dev.groupsurvival.gss.upgrade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import java.util.logging.Logger;
import org.bukkit.configuration.ConfigurationSection;

/**
 * 강화 종류 하나 (체력, 성급함, 포화). 단계 = level, steps[level] = level -> level+1 에 필요한 재료.
 */
public final class UpgradeTrack {

    public static final int MAX_REQUIREMENTS = 18; // 투입함 2줄(9칸 x 2)

    private final String id;
    private final String name;
    private final int start;
    private final int max;
    private final Map<Integer, List<Requirement>> steps;
    private final IntFunction<String> label;
    private final Map<Integer, AdvancementRequirement> advancements;
    /** 소진됐을 때 대체 재료: 원래 재료 키 → 대체 재료들 */
    private Map<String, List<Requirement>> alternatives = Map.of();

    private UpgradeTrack(String id, String name, int start, Map<Integer, List<Requirement>> steps,
                         Map<Integer, AdvancementRequirement> advancements, IntFunction<String> label) {
        this.id = id;
        this.name = name;
        this.start = start;
        this.steps = steps;
        this.advancements = advancements;
        this.label = label;
        int last = start - 1;
        for (int level : steps.keySet()) last = Math.max(last, level);
        this.max = last + 1;
    }

    public static UpgradeTrack load(String id, String name, int start, ConfigurationSection stepsSection,
                                    ConfigurationSection advancementSection, IntFunction<String> label, Logger logger) {
        Map<Integer, List<Requirement>> steps = new TreeMap<>();
        if (stepsSection != null) {
            for (String levelKey : stepsSection.getKeys(false)) {
                int level;
                try {
                    level = Integer.parseInt(levelKey.trim());
                } catch (NumberFormatException e) {
                    logger.warning("[" + name + " 강화] 단계 번호가 숫자가 아님: " + levelKey);
                    continue;
                }
                ConfigurationSection section = stepsSection.getConfigurationSection(levelKey);
                if (section == null) continue;
                List<Requirement> list = new ArrayList<>();
                for (String itemKey : section.getKeys(false)) {
                    int amount = section.getInt(itemKey, 0);
                    if (amount <= 0) continue;
                    try {
                        list.add(Requirement.parse(itemKey, amount));
                    } catch (IllegalArgumentException e) {
                        logger.warning("[" + name + " 강화] " + level + "단계: " + e.getMessage());
                    }
                }
                if (list.size() > MAX_REQUIREMENTS) {
                    logger.warning("[" + name + " 강화] " + level + "단계 재료가 " + MAX_REQUIREMENTS + "개를 넘어 앞의 "
                            + MAX_REQUIREMENTS + "개만 사용합니다.");
                    list = new ArrayList<>(list.subList(0, MAX_REQUIREMENTS));
                }
                if (level >= start && !list.isEmpty()) steps.put(level, Collections.unmodifiableList(list));
            }
        }
        Map<Integer, AdvancementRequirement> advancements = new TreeMap<>();
        if (advancementSection != null) {
            for (String levelKey : advancementSection.getKeys(false)) {
                int level;
                try {
                    level = Integer.parseInt(levelKey.trim());
                } catch (NumberFormatException e) {
                    logger.warning("[" + name + " 강화] 도전과제 조건의 단계 번호가 숫자가 아님: " + levelKey);
                    continue;
                }
                AdvancementRequirement requirement;
                if (advancementSection.isList(levelKey)) {
                    List<String> missing = new ArrayList<>();
                    requirement = AdvancementRequirement.ofKeys(advancementSection.getStringList(levelKey), missing);
                    for (String key : missing) {
                        logger.warning("[" + name + " 강화] " + level + "단계: 없는 도전과제 " + key);
                    }
                } else {
                    requirement = AdvancementRequirement.ofCount(advancementSection.getInt(levelKey, 0));
                }
                if (!requirement.isEmpty()) advancements.put(level, requirement);
            }
        }
        if (steps.isEmpty()) logger.warning("[" + name + " 강화] 설정에 재료가 하나도 없어서 이 강화는 바로 최대 단계로 보입니다.");
        return new UpgradeTrack(id, name, start, steps, advancements, label);
    }

    public String id() {
        return id;
    }

    public String name() {
        return name;
    }

    /** 이름 + 을/를 (받침에 맞춰) */
    public String nameObject() {
        char last = name.charAt(name.length() - 1);
        boolean batchim = last >= 0xAC00 && last <= 0xD7A3 && (last - 0xAC00) % 28 != 0;
        return name + (batchim ? "을" : "를");
    }

    public int start() {
        return start;
    }

    public int max() {
        return max;
    }

    /** 대체 재료 불러오기 (config 의 <강화>.alternatives) */
    public void loadAlternatives(ConfigurationSection section, Logger logger) {
        if (section == null) return;
        Map<String, List<Requirement>> map = new java.util.HashMap<>();
        for (String original : section.getKeys(false)) {
            ConfigurationSection items = section.getConfigurationSection(original);
            if (items == null) continue;
            List<Requirement> list = new ArrayList<>();
            for (String itemKey : items.getKeys(false)) {
                int amount = items.getInt(itemKey, 0);
                if (amount <= 0) continue;
                try {
                    list.add(Requirement.parse(itemKey, amount));
                } catch (IllegalArgumentException e) {
                    logger.warning("[" + name + " 강화] 대체 재료 (" + original + "): " + e.getMessage());
                }
            }
            if (!list.isEmpty()) map.put(Exhaustion.normalize(original), List.copyOf(list));
        }
        this.alternatives = map;
    }

    /** 이 강화에 대체 재료가 정해진 재료 키들 */
    public java.util.Set<String> alternativeKeys() {
        return alternatives.keySet();
    }

    public List<Requirement> requirements(int level) {
        List<Requirement> list = steps.getOrDefault(level, List.of());
        // 맵에서 소진된 재료 → 대체 재료 (같은 재료가 이미 있으면 개수를 합침)
        if (!alternatives.isEmpty() && list.stream().anyMatch(r -> alternatives.containsKey(Exhaustion.normalize(r.key()))
                && Exhaustion.isExhausted(r.key()))) {
            java.util.LinkedHashMap<String, Requirement> merged = new java.util.LinkedHashMap<>();
            for (Requirement r : list) {
                // 조건(예: 유황 동굴이 있을 때만)을 먼저 따지고 나서 대체 (조건이 다른 재료끼리 합쳐지지 않게)
                if (!r.conditionMet(dev.groupsurvival.gss.feature.BorderLogFeature::hasBlock)) continue;
                List<Requirement> alt = alternatives.get(Exhaustion.normalize(r.key()));
                if (alt != null && Exhaustion.isExhausted(r.key())) {
                    for (Requirement a : alt) {
                        merged.merge(a.key(), a, (x, y) -> x.withAmount(x.amount() + y.amount()));
                    }
                } else {
                    merged.merge(r.key(), r, (x, y) -> x.withAmount(x.amount() + y.amount()));
                }
            }
            list = List.copyOf(merged.values());
        }
        // "아이템?블록": 월드보더 안에서 그 블록이 발견되지 않았으면 빼기 (예: 창백한 정원이 없으면 수지 덩어리 없음)
        if (list.stream().anyMatch(Requirement::conditional)) {
            list = list.stream().filter(r -> r.conditionMet(dev.groupsurvival.gss.feature.BorderLogFeature::hasBlock)).toList();
        }
        Requirement logs = null;
        for (Requirement requirement : list) {
            if (requirement.key().equals(Requirement.BORDER_LOGS)) logs = requirement;
        }
        if (logs == null) return list;
        // "#border_logs" → 월드보더 안에서 발견된 원목 종류마다 하나씩 (새로 발견되면 바로 늘어남) + 네더 자루 2종
        // 오버월드 원목이 아직 하나도 조사되지 않았으면 채울 수 없는 "조사 중" 재료 그대로
        List<org.bukkit.Material> found = dev.groupsurvival.gss.feature.BorderLogFeature.required();
        if (found.isEmpty()) return list;
        List<Requirement> expanded = new ArrayList<>();
        for (Requirement requirement : list) {
            if (requirement != logs) {
                expanded.add(requirement);
                continue;
            }
            for (org.bukkit.Material log : found) {
                boolean listed = false;
                for (Requirement other : list) if (other.key().equals(log.name())) listed = true;
                if (!listed) expanded.add(Requirement.grouped(log, logs.amount(), Requirement.BORDER_LOGS_NAME));
            }
        }
        return expanded.size() > MAX_REQUIREMENTS ? List.copyOf(expanded.subList(0, MAX_REQUIREMENTS)) : expanded;
    }

    /** level -> level+1 강화의 도전과제 조건 (없으면 null) */
    public AdvancementRequirement advancementRequirement(int level) {
        return advancements.get(level);
    }

    public String label(int level) {
        return label.apply(level);
    }

    public Requirement find(int level, String key) {
        for (Requirement requirement : requirements(level)) {
            if (requirement.key().equals(key)) return requirement;
        }
        return null;
    }
}
