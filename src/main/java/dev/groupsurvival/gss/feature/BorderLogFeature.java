package dev.groupsurvival.gss.feature;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Orientable;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 월드보더 안에서 실제로 생성된 원목 종류 기록.
 * - 범위: 설정된 월드보더 단계 중 가장 큰 단계 (보더 단계를 더 추가하면 범위도 넓어짐)
 * - 청크가 처음 로드될 때 한 번 검사 (Chunky 로 미리 생성하면 전체가 기록됨). 구조물의 원목도 포함
 * - 강화 재료에 "#border_logs: 개수" 를 쓰면, 기록된 원목 종류마다 그 개수가 필요한 재료가 됨 (새로 발견되면 바로 추가)
 * - 소진 재료의 출처 구조물(묻힌 보물, 바다 유적 등, exhaustion.sources)도 위치를 기록 → 보더가 넓어져 새 지역에서 발견되면 소진 재료가 복구됨
 * 기록: plugins/GroupSurvivalSystem/border-logs.yml
 */
public final class BorderLogFeature implements Listener {

    /** 26.3 의 원목 (껍질 벗긴 원목·나무 블록 제외, 네더 자루 제외) */
    public static final List<Material> LOGS = List.of(Material.OAK_LOG, Material.SPRUCE_LOG, Material.BIRCH_LOG,
            Material.JUNGLE_LOG, Material.ACACIA_LOG, Material.DARK_OAK_LOG, Material.MANGROVE_LOG, Material.CHERRY_LOG,
            Material.PALE_OAK_LOG, Material.POPLAR_LOG);

    /** 원목 외에 기록하는 블록 (조건부 재료용: 유황 = 유황 동굴, 점적석 블록 = 점적석 동굴, 이끼 블록 = 무성한 동굴) */
    public static final List<Material> OTHER_BLOCKS = List.of(Material.SULFUR, Material.DRIPSTONE_BLOCK, Material.MOSS_BLOCK);
    /** 원목 + 그 밖의 기록 대상 */
    private static final List<Material> TRACKED;

    static {
        List<Material> all = new ArrayList<>(LOGS);
        all.addAll(OTHER_BLOCKS);
        TRACKED = List.copyOf(all);
    }

    private static final int SCAN_VERSION = 6; // 6: 소진 감지용 출처 상자 기록 // 5: 소진 재료 출처 구조물 위치 기록 // 4: 가장 가까운 위치(거리)까지 기록 // 기록 대상이 늘면 올림 (이미 검사한 청크도 다시 검사)
    /** 지금까지 발견된 원목 (강화 재료에서 읽음) */
    private static final Set<Material> found = ConcurrentHashMap.newKeySet();

    /** 네더 자루 (네더는 월드보더가 없으므로 조사 없이 항상 포함) */
    public static final List<Material> NETHER_STEMS = List.of(Material.CRIMSON_STEM, Material.WARPED_STEM);

    /** 강화에 필요한 원목: 발견된 오버월드 원목 + 네더 자루. 오버월드 원목이 하나도 조사되지 않았으면 빈 목록 */
    public static List<Material> required() {
        List<Material> list = found();
        if (list.isEmpty()) return list;
        list.addAll(NETHER_STEMS);
        return list;
    }

    /** 블록마다 보더 중심에서 가장 가까운 발견 위치까지의 거리 (가로·세로 중 큰 쪽, 블록) */
    private static final Map<Material, Double> nearest = new ConcurrentHashMap<>();
    /** 판단 범위(한 변) = max(기준 단계 크기, 지금 적용된 보더 단계 크기) */
    private static volatile double baseSize = 10000;
    private static volatile java.util.function.DoubleSupplier currentSize = () -> 0;

    /** 출처 구조물 위치 (구조물 키 → "x,z" 가운데 좌표들) */
    private static final Map<String, Set<String>> structures = new ConcurrentHashMap<>();
    private static volatile double centerX, centerZ;
    private static volatile boolean structuresChanged;

    /** 이 구조물(키, 끝이 * 면 앞부분이 같은 것 전부)의 보더 중심에서의 거리들 (가로·세로 중 큰 쪽) */
    public static List<Double> structureDistances(String pattern) {
        List<Double> list = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : structures.entrySet()) {
            if (!matches(pattern, e.getKey())) continue;
            for (String pos : e.getValue()) {
                String[] p = pos.split(",");
                try {
                    list.add(Math.max(Math.abs(Double.parseDouble(p[0]) - centerX), Math.abs(Double.parseDouble(p[1]) - centerZ)));
                } catch (RuntimeException ignored) {
                    // 잘못된 기록
                }
            }
        }
        return list;
    }

    public static boolean matches(String pattern, String key) {
        String p = pattern.toLowerCase(java.util.Locale.ROOT).replace("minecraft:", "");
        return p.endsWith("*") ? key.startsWith(p.substring(0, p.length() - 1)) : key.equals(p);
    }

    /** 기준 단계 판단 범위의 절반 (보더가 넓어지기 전) */
    public static double baseHalf() {
        return baseSize / 2;
    }

    /** 지금 판단 범위의 절반 (보더가 기준 단계보다 넓어지면 함께 넓어짐) */
    public static double centerX() {
        return centerX;
    }

    public static double centerZ() {
        return centerZ;
    }

    public static double judgeHalf() {
        return Math.max(baseSize, currentSize.getAsDouble()) / 2;
    }

    /** 지금 적용된 월드보더 크기 (WorldBorderFeature 에서 연결) */
    public static void setCurrentSize(java.util.function.DoubleSupplier supplier) {
        currentSize = supplier;
    }

    /** 판단 범위(3단계 보더, 더 넓어졌으면 그 보더) 안에서 이 블록이 발견됐는지 (조건부 재료) */
    public static boolean hasBlock(Material block) {
        Double distance = nearest.get(block);
        return distance != null && distance < judgeHalf();
    }

    /** 판단 범위 안에서 발견된 원목 종류 (LOGS 순서) */
    public static List<Material> found() {
        List<Material> list = new ArrayList<>();
        for (Material log : LOGS) if (hasBlock(log)) list.add(log);
        return list;
    }

    private final JavaPlugin plugin;
    private final NamespacedKey scanKey;
    private final File file;
    private double minX, maxX, minZ, maxZ;
    private final Map<Material, List<BlockData>> states = new EnumMap<>(Material.class);
    private final Map<Material, String> firstSeen = new EnumMap<>(Material.class);
    private long scanned;
    private boolean dirty;

    public BorderLogFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.scanKey = new NamespacedKey(plugin, "border_log_scan");
        this.file = new File(plugin.getDataFolder(), "border-logs.yml");
        var config = plugin.getConfig();
        double size = 0;
        for (Map<?, ?> stage : config.getMapList("world-border.stages")) {
            Object value = stage.get("size");
            if (value instanceof Number number) size = Math.max(size, number.doubleValue());
        }
        if (size <= 0) size = config.getDouble("border-logs.size", 10000);
        // 판단 기준 단계 (기본 3단계). 보더가 이보다 넓어지면 그 보더까지 포함해서 판단
        int baseStage = Math.max(1, config.getInt("border-logs.base-stage", 3));
        List<Map<?, ?>> stageList = config.getMapList("world-border.stages");
        double base = size;
        if (baseStage <= stageList.size() && stageList.get(baseStage - 1).get("size") instanceof Number n) base = n.doubleValue();
        baseSize = base;
        double cx = config.getDouble("world-border.center-x", 0), cz = config.getDouble("world-border.center-z", 0);
        centerX = cx;
        centerZ = cz;
        this.minX = cx - size / 2;
        this.maxX = cx + size / 2;
        this.minZ = cz - size / 2;
        this.maxZ = cz + size / 2;
        for (Material log : TRACKED) {
            List<BlockData> list = new ArrayList<>();
            BlockData data = log.createBlockData();
            if (data instanceof Orientable orientable) {
                for (var axis : orientable.getAxes()) {
                    Orientable copy = (Orientable) data.clone();
                    copy.setAxis(axis);
                    list.add(copy);
                }
            } else {
                list.add(data);
            }
            states.put(log, list);
        }
        load();
        // 기록은 모아서 저장 (Chunky 미리 생성 중 파일을 계속 쓰지 않게)
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            if (dirty) save();
            if (structuresChanged) {
                structuresChanged = false;
                dev.groupsurvival.gss.upgrade.Exhaustion.recheck("새 지역에서 구조물 발견");
            }
        }, 20L * 30, 20L * 30);
    }

    /** 월드보더를 더 넓혔을 때 기록 범위도 넓힘 (새 지역 청크가 로드되면 검사) */
    public void extendRange(double size) {
        if (size <= maxX - minX) return;
        minX = centerX - size / 2;
        maxX = centerX + size / 2;
        minZ = centerZ - size / 2;
        maxZ = centerZ + size / 2;
        plugin.getLogger().info("원목·구조물 기록 범위를 " + (int) size + "×" + (int) size + " 로 넓혔습니다");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        scan(event.getChunk());
    }

    /** 서버가 켜질 때 이미 로드돼 있던 청크도 검사 */
    public void scanLoaded() {
        for (World world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) scan(chunk);
        }
    }

    private void scan(Chunk chunk) {
        if (chunk.getWorld().getEnvironment() != World.Environment.NORMAL) return;
        double x0 = chunk.getX() * 16.0, z0 = chunk.getZ() * 16.0;
        if (x0 + 16 <= minX || x0 >= maxX || z0 + 16 <= minZ || z0 >= maxZ) return; // 가장 큰 보더 밖
        var pdc = chunk.getPersistentDataContainer();
        Integer version = pdc.get(scanKey, PersistentDataType.INTEGER);
        if (version != null && version >= SCAN_VERSION) return;
        // 이 청크에서 보더 중심에 가장 가까운 블록까지의 거리 (가로·세로 중 큰 쪽)
        double cx = (minX + maxX) / 2, cz = (minZ + maxZ) / 2;
        double dx = Math.max(0, Math.max(x0 - cx, cx - (x0 + 15))), dz = Math.max(0, Math.max(z0 - cz, cz - (z0 + 15)));
        double distance = Math.max(dx, dz);
        for (Material log : TRACKED) {
            Double known = nearest.get(log);
            if (known != null && known <= distance) continue; // 이미 더 가까운 곳에서 발견
            for (BlockData state : states.get(log)) {
                if (chunk.contains(state)) {
                    boolean isNew = !found.contains(log);
                    found.add(log);
                    nearest.put(log, distance);
                    firstSeen.put(log, chunk.getWorld().getName() + " " + (chunk.getX() * 16 + 8) + ", " + (chunk.getZ() * 16 + 8));
                    if (isNew) plugin.getLogger().info("월드보더 안에서 새로 발견: " + log.name() + " (청크 " + chunk.getX() + ", " + chunk.getZ() + ")");
                    break;
                }
            }
        }
        // 소진 재료의 출처 구조물 위치
        for (org.bukkit.generator.structure.GeneratedStructure generated : chunk.getStructures()) {
            var structureKey = io.papermc.paper.registry.RegistryAccess.registryAccess().getRegistry(io.papermc.paper.registry.RegistryKey.STRUCTURE).getKey(generated.getStructure());
            if (structureKey == null) continue;
            String key = structureKey.getKey();
            if (!dev.groupsurvival.gss.upgrade.Exhaustion.isSource(key)) continue;
            var box = generated.getBoundingBox();
            String pos = (int) box.getCenterX() + "," + (int) box.getCenterZ();
            if (structures.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(pos)) structuresChanged = true;
        }
        dev.groupsurvival.gss.upgrade.LootSources.scanChunk(chunk);
        pdc.set(scanKey, PersistentDataType.INTEGER, SCAN_VERSION);
        scanned++;
        dirty = true;
    }

    // ───────────────────────── 이미 생성된 청크 검사 (gss logs scan) ─────────────────────────

    private boolean scanning;

    /**
     * 가장 큰 보더 안의 "이미 생성된" 청크를 차례로 불러와 검사 (Chunky 는 이미 생성된 청크를 다시 불러오지 않으므로).
     * 새로 생성하지는 않음. 동시에 불러오는 수를 제한해서 서버 부담을 줄임.
     */
    public void scanExisting(java.util.function.Consumer<String> out) {
        if (scanning) {
            out.accept("[GSS] 이미 검사 중입니다.");
            return;
        }
        World world = null;
        for (World w : plugin.getServer().getWorlds()) if (w.getEnvironment() == World.Environment.NORMAL) { world = w; break; }
        if (world == null) return;
        final World target = world;
        int cx0 = (int) Math.floor(minX / 16), cx1 = (int) Math.floor((maxX - 1) / 16);
        int cz0 = (int) Math.floor(minZ / 16), cz1 = (int) Math.floor((maxZ - 1) / 16);
        long total = (long) (cx1 - cx0 + 1) * (cz1 - cz0 + 1);
        scanning = true;
        out.accept("[GSS] 이미 생성된 청크 검사 시작 (최대 " + total + "청크, 생성되지 않은 청크는 건너뜀)");
        final int[] cursor = {cx0, cz0};
        final long[] done = {0}, loaded = {0};
        final int[] inFlight = {0};
        final long[] nextReport = {total / 10};
        plugin.getServer().getScheduler().runTaskTimer(plugin, task -> {
            int started = 0;
            while (inFlight[0] < 32 && started < 400 && cursor[0] <= cx1) {
                int x = cursor[0], z = cursor[1];
                if (++cursor[1] > cz1) { cursor[1] = cz0; cursor[0]++; }
                started++;
                done[0]++;
                if (!target.isChunkGenerated(x, z)) continue;
                inFlight[0]++;
                target.getChunkAtAsync(x, z, false).whenComplete((chunk, error) -> plugin.getServer().getScheduler().runTask(plugin, () -> {
                    inFlight[0]--;
                    if (chunk != null) {
                        loaded[0]++;
                        scan(chunk);
                    }
                }));
            }
            if (done[0] >= nextReport[0] && total > 0) {
                out.accept("[GSS] 원목 검사 " + (done[0] * 100 / total) + "% (불러온 청크 " + loaded[0] + ", 발견 " + found().size() + "종)");
                nextReport[0] += total / 10;
            }
            if (cursor[0] > cx1 && inFlight[0] == 0) {
                task.cancel();
                scanning = false;
                save();
                out.accept("[GSS] 원목 검사 끝: 불러온 청크 " + loaded[0] + "개, 발견 " + found().size() + " / " + LOGS.size() + "종");
            }
        }, 1L, 1L);
    }

    public List<String> status() {
        List<String> lines = new ArrayList<>();
        long total = (long) Math.ceil((maxX - minX) / 16) * (long) Math.ceil((maxZ - minZ) / 16);
        lines.add("[GSS] 월드보더 안 원목: " + found().size() + " / " + LOGS.size() + "종 발견 (범위 "
                + (int) (maxX - minX) + "×" + (int) (maxZ - minZ) + ", 검사한 청크 " + scanned + " / 약 " + total + ")");
        lines.add("  (네더 자루 " + NETHER_STEMS + " 는 조사 없이 항상 포함)");
        lines.add("  판단 범위: " + (int) (judgeHalf() * 2) + "×" + (int) (judgeHalf() * 2)
                + " (기준 단계 " + (int) baseSize + ", 보더가 더 넓어지면 함께 넓어짐)");
        for (Material block : TRACKED) {
            Double distance = nearest.get(block);
            String mark = hasBlock(block) ? "✔ " : found.contains(block) ? "△ " : "✘ ";
            lines.add("  " + mark + block.name() + (OTHER_BLOCKS.contains(block) ? " (조건부 재료용)" : "")
                    + (distance != null ? "  (가장 가까운 곳: 중심에서 " + Math.round(distance) + "블록"
                    + (hasBlock(block) ? "" : ", 판단 범위 밖") + ")" : ""));
        }
        if (scanned < total) {
            lines.add("  ※ 아직 검사하지 않은 청크가 있습니다. Chunky 로 미리 생성하면 새로 생성되는 청크는 바로 검사되고,");
            lines.add("    이미 생성돼 있던 청크는 \"gss logs scan\" 으로 검사하세요.");
        }
        return lines;
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        scanned = yaml.getLong("scanned-chunks", 0);
        var structureSection = yaml.getConfigurationSection("structures");
        if (structureSection != null) {
            for (String key : structureSection.getKeys(false)) {
                Set<String> set = ConcurrentHashMap.newKeySet();
                set.addAll(structureSection.getStringList(key));
                structures.put(key, set);
            }
        }
        var section = yaml.getConfigurationSection("found");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            if (material == null || !TRACKED.contains(material)) continue;
            found.add(material);
            if (section.isConfigurationSection(key)) {
                firstSeen.put(material, section.getString(key + ".first", ""));
                nearest.put(material, section.getDouble(key + ".nearest", 0));
            } else {
                // 예전 형식 (처음 발견 위치만): 그 위치로 거리를 어림 (다시 검사하면 정확해짐)
                String first = section.getString(key, "");
                firstSeen.put(material, first);
                nearest.put(material, distanceOf(first));
            }
        }
    }

    /** "world 104, -408" → 보더 중심에서의 거리 */
    private double distanceOf(String location) {
        try {
            String[] parts = location.substring(location.indexOf(' ') + 1).split(",");
            double x = Double.parseDouble(parts[0].trim()), z = Double.parseDouble(parts[1].trim());
            return Math.max(Math.abs(x - (minX + maxX) / 2), Math.abs(z - (minZ + maxZ) / 2));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("scanned-chunks", scanned);
        for (Map.Entry<String, Set<String>> e : structures.entrySet()) yaml.set("structures." + e.getKey(), new ArrayList<>(e.getValue()));
        for (Material block : TRACKED) {
            if (!found.contains(block)) continue;
            yaml.set("found." + block.name() + ".first", firstSeen.getOrDefault(block, ""));
            yaml.set("found." + block.name() + ".nearest", nearest.getOrDefault(block, 0.0));
        }
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().warning("border-logs.yml 저장 실패: " + e);
        }
    }
}
