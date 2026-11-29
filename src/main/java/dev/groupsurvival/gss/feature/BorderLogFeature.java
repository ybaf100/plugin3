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

    private static final int SCAN_VERSION = 3; // 기록 대상이 늘면 올림 (이미 검사한 청크도 다시 검사)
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

    /** 월드보더 안에서 이 블록이 발견됐는지 (조건부 재료) */
    public static boolean hasBlock(Material block) {
        return found.contains(block);
    }

    /** 발견된 원목 종류 (LOGS 순서) */
    public static List<Material> found() {
        List<Material> list = new ArrayList<>();
        for (Material log : LOGS) if (found.contains(log)) list.add(log);
        return list;
    }

    private final JavaPlugin plugin;
    private final NamespacedKey scanKey;
    private final File file;
    private final double minX, maxX, minZ, maxZ;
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
        double cx = config.getDouble("world-border.center-x", 0), cz = config.getDouble("world-border.center-z", 0);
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
        }, 20L * 30, 20L * 30);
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
        for (Material log : TRACKED) {
            if (found.contains(log)) continue;
            for (BlockData state : states.get(log)) {
                if (chunk.contains(state)) {
                    found.add(log);
                    firstSeen.put(log, chunk.getWorld().getName() + " " + (chunk.getX() * 16 + 8) + ", " + (chunk.getZ() * 16 + 8));
                    plugin.getLogger().info("월드보더 안에서 새로 발견: " + log.name() + " (청크 " + chunk.getX() + ", " + chunk.getZ() + ")");
                    break;
                }
            }
        }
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
        for (Material log : LOGS) {
            lines.add("  " + (found.contains(log) ? "✔ " : "✘ ") + log.name()
                    + (firstSeen.containsKey(log) ? "  (처음 발견: " + firstSeen.get(log) + ")" : ""));
        }
        for (Material block : OTHER_BLOCKS) {
            lines.add("  " + (found.contains(block) ? "✔ " : "✘ ") + block.name() + " (조건부 재료용)"
                    + (firstSeen.containsKey(block) ? "  (처음 발견: " + firstSeen.get(block) + ")" : ""));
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
        var section = yaml.getConfigurationSection("found");
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            if (material == null || !TRACKED.contains(material)) continue;
            found.add(material);
            firstSeen.put(material, section.getString(key, ""));
        }
    }

    public void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("scanned-chunks", scanned);
        for (Material block : TRACKED) if (found.contains(block)) yaml.set("found." + block.name(), firstSeen.getOrDefault(block, ""));
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().warning("border-logs.yml 저장 실패: " + e);
        }
    }
}
