package dev.groupsurvival.gss.upgrade;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;

/**
 * 강화 재료 하나. key 는 아이템 이름(Material) 또는 그룹.
 *   #concrete         = 아무 색 콘크리트
 *   #cooked_meat      = 구운 고기/생선 (소, 돼지, 닭, 양, 토끼, 대구, 연어 — 날것은 안 됨)
 *   #border_logs      = 월드보더(가장 큰 단계) 안에서 발견된 원목 종류마다 이 개수 (UpgradeTrack 에서 원목별 재료로 펼침)
 *   #distinct_sherds  = 서로 다른 도자기 조각 N종 (종류마다 1개, 같은 종류는 한 번만)
 *   아이템@마법        = 그 마법이 부여된 아이템 (예: ENCHANTED_BOOK@channeling = 뇌우 마법이 부여된 책)
 *   아이템@마법:레벨   = 그 레벨 이상 (예: ENCHANTED_BOOK@efficiency:5 = 효율 V 마법이 부여된 책)
 *   아이템?블록        = 월드보더 안에서 그 블록이 발견됐을 때만 요구 (예: POPLAR_LOG?poplar_log = 포플러가 있을 때만 포플러 원목)
 *   아이템?!블록       = 그 블록이 발견되지 않았을 때만 요구 (대체 재료). & 로 여러 조건을 묶음
 *                        (예: DRIPSTONE_BLOCK?!sulfur&dripstone_block = 유황 동굴이 없고 점적석 동굴이 있을 때)
 * 이름이 바뀌었거나 마법이 부여된 아이템도 종류만 맞으면 인정.
 */
public record Requirement(String key, Material icon, int amount, Component name, boolean distinct, Enchantment enchantment,
                          String group, List<Material> requires, List<Material> excludes) {

    public static final String BORDER_LOGS = "#border_logs";
    public static final String DISTINCT_SHERDS = "#distinct_sherds";

    private static final Set<Material> COOKED_MEAT = Set.of(Material.COOKED_BEEF, Material.COOKED_PORKCHOP,
            Material.COOKED_CHICKEN, Material.COOKED_MUTTON, Material.COOKED_RABBIT, Material.COOKED_COD,
            Material.COOKED_SALMON);

    /** 월드보더 내에서 얻을 수 있는 모든 원목 (묶음 이름) */
    public static final String BORDER_LOGS_NAME = "월드보더 내에서 얻을 수 있는 모든 원목";

    public Requirement(String key, Material icon, int amount, Component name) {
        this(key, icon, amount, name, false, null, null, List.of(), List.of());
    }

    public Requirement(String key, Material icon, int amount, Component name, boolean distinct, Enchantment enchantment) {
        this(key, icon, amount, name, distinct, enchantment, null, List.of(), List.of());
    }

    public Requirement(String key, Material icon, int amount, Component name, boolean distinct, Enchantment enchantment, String group) {
        this(key, icon, amount, name, distinct, enchantment, group, List.of(), List.of());
    }

    private Requirement withConditions(List<Material> requires, List<Material> excludes) {
        return new Requirement(key, icon, amount, name, distinct, enchantment, group, List.copyOf(requires), List.copyOf(excludes));
    }

    /** 개수만 바꾼 복사본 (대체 재료를 합칠 때) */
    public Requirement withAmount(int newAmount) {
        return new Requirement(key, icon, newAmount, name, distinct, enchantment, group, requires, excludes);
    }

    /** 원래 재료의 조건(예: 유황 동굴이 있을 때만)을 대체 재료에도 그대로 */
    public Requirement inheritConditions(Requirement original) {
        if (!original.conditional()) return this;
        return new Requirement(key, icon, amount, name, distinct, enchantment, group, original.requires(), original.excludes());
    }

    /** 조건이 붙은 재료인지 */
    public boolean conditional() {
        return !requires.isEmpty() || !excludes.isEmpty();
    }

    /** 조건 판단: requires 는 모두 발견, excludes 는 모두 미발견이어야 요구 */
    public boolean conditionMet(java.util.function.Predicate<Material> found) {
        for (Material block : requires) if (!found.test(block)) return false;
        for (Material block : excludes) if (found.test(block)) return false;
        return true;
    }

    /** 묶음 재료(#border_logs)를 펼친 재료 하나 (예: 참나무 원목, 묶음 = 월드보더 내에서 얻을 수 있는 모든 원목) */
    public static Requirement grouped(Material material, int amount, String group) {
        return new Requirement(material.name(), material, amount, Component.translatable(material.translationKey()), false, null, group);
    }

    public static Requirement parse(String rawKey, int amount) {
        String key = rawKey.trim();
        int question = key.indexOf('?');
        if (question > 0) {
            List<Material> requires = new java.util.ArrayList<>(), excludes = new java.util.ArrayList<>();
            for (String part : key.substring(question + 1).split("&")) {
                String name = part.trim();
                boolean not = name.startsWith("!");
                if (not) name = name.substring(1).trim();
                Material block = Material.matchMaterial(name.toUpperCase(Locale.ROOT));
                if (block == null || !block.isBlock()) throw new IllegalArgumentException("알 수 없는 블록 (조건): " + rawKey);
                (not ? excludes : requires).add(block);
            }
            return parse(key.substring(0, question), amount).withConditions(requires, excludes);
        }
        if (key.equalsIgnoreCase("#concrete")) {
            return new Requirement("#concrete", Material.WHITE_CONCRETE, amount, Component.text("콘크리트 (아무 색)"));
        }
        if (key.equalsIgnoreCase(BORDER_LOGS)) {
            // 원목이 아직 하나도 기록되지 않았을 때만 이 모양 그대로 남음 (채울 수 없음)
            return new Requirement(BORDER_LOGS, Material.OAK_LOG, amount,
                    Component.text(BORDER_LOGS_NAME + " (아직 조사 중)"), false, null, BORDER_LOGS_NAME);
        }
        if (key.equalsIgnoreCase("#cooked_meat")) {
            return new Requirement("#cooked_meat", Material.COOKED_BEEF, amount, Component.text("구운 고기·생선 (종류 상관없음)"));
        }
        if (key.equalsIgnoreCase(DISTINCT_SHERDS)) {
            return new Requirement(DISTINCT_SHERDS, Material.ARCHER_POTTERY_SHERD, amount,
                    Component.text("서로 다른 도자기 조각 (종류마다 1개)"), true, null);
        }
        int at = key.indexOf('@');
        if (at > 0) {
            Material material = material(key.substring(0, at), rawKey);
            String enchantName = key.substring(at + 1).trim().toLowerCase(Locale.ROOT);
            int level = 1;
            java.util.regex.Matcher lv = java.util.regex.Pattern.compile("^(.+):(\\d+)$").matcher(enchantName);
            if (lv.matches()) {
                level = Math.max(1, Integer.parseInt(lv.group(2)));
                enchantName = lv.group(1);
            }
            NamespacedKey enchantKey = NamespacedKey.fromString(enchantName.contains(":") ? enchantName : "minecraft:" + enchantName);
            Enchantment enchantment = enchantKey == null ? null : io.papermc.paper.registry.RegistryAccess.registryAccess().getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT).get(enchantKey);
            if (enchantment == null) throw new IllegalArgumentException("알 수 없는 마법: " + rawKey);
            Component enchantText = level > 1 ? enchantment.description().append(Component.text(" " + roman(level))) : enchantment.description();
            Component name = material == Material.ENCHANTED_BOOK
                    ? enchantText.append(Component.text(" 마법이 부여된 책"))
                    : enchantText.append(Component.text(" 마법이 부여된 ")).append(Component.translatable(material.translationKey()));
            return new Requirement(material.name() + "@" + enchantKey.getKey() + (level > 1 ? ":" + level : ""), material, amount, name, false, enchantment);
        }
        Material material = material(key, rawKey);
        return new Requirement(material.name(), material, amount, Component.translatable(material.translationKey()));
    }

    private static String roman(int n) {
        String[] r = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};
        return n < r.length ? r[n] : String.valueOf(n);
    }

    /** 마법 재료의 최소 레벨 (key 끝의 :레벨, 없으면 1) */
    public int enchantLevel() {
        int colon = key.lastIndexOf(':');
        if (enchantment == null || colon < 0) return 1;
        try {
            return Integer.parseInt(key.substring(colon + 1));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static Material material(String name, String rawKey) {
        Material material = Material.matchMaterial(name.trim().toUpperCase(Locale.ROOT));
        if (material == null || !material.isItem() || material.isAir()) {
            throw new IllegalArgumentException("알 수 없는 아이템: " + rawKey);
        }
        return material;
    }

    public boolean matches(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return false;
        Material material = stack.getType();
        if (enchantment != null) {
            if (material != icon) return false;
            int level = enchantLevel();
            if (stack.getItemMeta() instanceof EnchantmentStorageMeta stored && stored.getStoredEnchantLevel(enchantment) >= level) return true;
            return stack.getEnchantmentLevel(enchantment) >= level;
        }
        return switch (key) {
            case "#concrete" -> material.name().endsWith("_CONCRETE");
            case "#cooked_meat" -> COOKED_MEAT.contains(material);
            case DISTINCT_SHERDS -> material.name().endsWith("_POTTERY_SHERD");
            case BORDER_LOGS -> false;
            default -> material.name().equals(key);
        };
    }

    /** 종류별 재료에서 "이 종류를 이미 넣었는지" 기록하는 키 */
    public String typeKey(Material material) {
        return key + ":" + material.name();
    }

    /** 인벤토리(storage)에서 이 재료로 더 넣을 수 있는 양 (종류별 재료는 아직 안 넣은 서로 다른 종류 수) */
    public int usable(ItemStack[] storage, Map<String, Integer> progress) {
        int total = 0;
        Set<Material> types = new HashSet<>();
        for (ItemStack stack : storage) {
            if (!matches(stack)) continue;
            if (distinct) {
                if (progress.getOrDefault(typeKey(stack.getType()), 0) <= 0 && types.add(stack.getType())) total++;
            } else {
                total += stack.getAmount();
            }
        }
        return total;
    }
}
