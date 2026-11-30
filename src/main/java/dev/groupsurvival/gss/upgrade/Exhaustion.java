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
 * - 지금은 관리자가 콘솔에서 표시 (gss exhausted add|remove|list). 자동 감지는 다음 업데이트 예정
 * - linked: A 가 소진되면 B 도 소진된 것으로 봄 (예: 바다의 심장 → 전달체)
 */
public final class Exhaustion {

    private static final Set<String> items = ConcurrentHashMap.newKeySet();
    private static final Map<String, String> linked = new ConcurrentHashMap<>();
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
        for (String key : owner.getConfig().getStringList("exhaustion.items")) items.add(normalize(key));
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

    public static boolean add(String key) {
        boolean changed = items.add(normalize(key));
        if (changed) save();
        return changed;
    }

    public static boolean remove(String key) {
        boolean changed = items.remove(normalize(key));
        if (changed) save();
        return changed;
    }

    public static List<String> list() {
        List<String> result = new ArrayList<>(new TreeSet<>(items));
        for (Map.Entry<String, String> entry : linked.entrySet()) {
            if (items.contains(entry.getValue())) result.add(entry.getKey() + " (" + entry.getValue() + " 소진으로 함께)");
        }
        return result;
    }

    private static void save() {
        if (plugin == null) return;
        plugin.getConfig().set("exhaustion.items", new ArrayList<>(new TreeSet<>(items)));
        plugin.saveConfig();
    }
}
