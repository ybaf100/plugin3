package dev.groupsurvival.gss.upgrade;

import dev.groupsurvival.gss.feature.BorderLogFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ElderGuardian;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.loot.Lootable;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 소진 재료 자동 감지.
 * 월드보더 안의 "출처 상자"(루트 테이블이 아직 안 열린 상자·수상한 모래/자갈·상자 광산 수레, 스펀지는 엘더 가디언)를
 * 청크가 처음 검사될 때 기록하고, 열리면(아이템 생성) 지움. 판단 범위 안의 출처가 모두 열리면:
 *   - 상자마다 반드시 나오는 재료(certain, 기본 바다의 심장) + 판단 범위 청크를 모두 검사함 → 자동 소진 처리
 *   - 그 밖 → "소진된 것 같음" 알림 (관리자가 확인 후 gss exhausted add)
 * 자동 소진 처리한 재료는 보더가 넓어져 새 출처가 생기면 자동으로 해제.
 * 저장: plugins/GroupSurvivalSystem/loot-sources.dat
 */
public final class LootSources implements Listener {

    private static final String ELDER = "entity/elder_guardian";
    /** 판단 범위 청크를 이만큼 이상 검사해야 알림 */
    private static final double MIN_COVERAGE = 0.95;

    private static volatile LootSources current;

    /** 출처 하나: 상자 위치 또는 엔티티 */
    private static final class Source {
        final String table;
        final int x, y, z;
        volatile boolean opened;

        Source(String table, int x, int y, int z, boolean opened) {
            this.table = table;
            this.x = x;
            this.y = y;
            this.z = z;
            this.opened = opened;
        }
    }

    /** 재료별 상태 */
    private static final class ItemState {
        boolean suspected; // "소진된 것 같음" 알림을 이미 보냄
        boolean auto;      // 이 기능이 자동으로 소진 처리함
    }

    private final JavaPlugin plugin;
    private final Path file;
    private final boolean enabled;
    /** 재료 → 루트 테이블 패턴 */
    private final Map<String, List<String>> itemTables = new LinkedHashMap<>();
    private final Set<String> certain = new HashSet<>();
    private final Map<String, String> names = new LinkedHashMap<>();
    /** "b:x,y,z" 또는 "e:uuid" → 출처 */
    private final Map<String, Source> sources = new ConcurrentHashMap<>();
    /** 청크 키 → 그 청크의 상자 출처 id (청크가 내려갈 때 다시 확인) */
    private final Map<Long, Set<String>> byChunk = new ConcurrentHashMap<>();
    /** 검사한 청크 (region 32×32 마다 비트 1024개) */
    private final Map<Long, long[]> scanned = new ConcurrentHashMap<>();
    private final Map<String, ItemState> states = new ConcurrentHashMap<>();
    private volatile boolean dirty, changed;

    public LootSources(JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = plugin.getDataFolder().toPath().resolve("loot-sources.dat");
        var config = plugin.getConfig();
        this.enabled = config.getBoolean("exhaustion.auto.enabled", true);
        for (String key : config.getStringList("exhaustion.auto.certain")) certain.add(Exhaustion.normalize(key));
        ConfigurationSection section = config.getConfigurationSection("exhaustion.auto.loot-tables");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                List<String> list = new ArrayList<>();
                for (String t : section.getStringList(key)) list.add(t.trim().toLowerCase(Locale.ROOT).replace("minecraft:", ""));
                if (!list.isEmpty()) itemTables.put(Exhaustion.normalize(key), list);
            }
        }
        names.put("HEART_OF_THE_SEA", "바다의 심장");
        names.put("ECHO_SHARD", "메아리 조각");
        names.put("SILENCE_ARMOR_TRIM_SMITHING_TEMPLATE", "침묵 형판");
        names.put("VEX_ARMOR_TRIM_SMITHING_TEMPLATE", "벡스 형판");
        names.put("MUSIC_DISC_RELIC", "음반 Relic");
        names.put("MUSIC_DISC_BOUNCE", "음반 Bounce");
        names.put("ABANDONED_CAMP_MAP", "야영지 지도");
        names.put("#distinct_sherds", "도자기 조각");
        names.put("SPONGE", "스펀지");
        load();
    }

    public static LootSources current() {
        return current;
    }

    public void start() {
        if (!enabled) return;
        current = this;
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (changed) {
                changed = false;
                evaluate();
            }
            if (dirty) saveAsync();
        }, 20L * 30, 20L * 30);
    }

    public void shutdown() {
        if (current == this) current = null;
        if (dirty) writeFile(serialize());
    }

    // ───────────────────────── 기록 ─────────────────────────

    /** 이 루트 테이블이 감시 대상인지 */
    private boolean tracked(String table) {
        for (List<String> patterns : itemTables.values()) {
            for (String p : patterns) if (matches(p, table)) return true;
        }
        return false;
    }

    private static boolean matches(String pattern, String table) {
        return pattern.endsWith("*") ? table.startsWith(pattern.substring(0, pattern.length() - 1)) : table.equals(pattern);
    }

    private static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xffffffffL);
    }

    /** 월드보더 안 청크를 처음 검사할 때 (BorderLogFeature 에서 부름) */
    public static void scanChunk(Chunk chunk) {
        LootSources self = current;
        if (self != null) self.scan(chunk);
    }

    private void scan(Chunk chunk) {
        for (BlockState state : chunk.getTileEntities(false)) {
            if (!(state instanceof Lootable lootable) || !lootable.hasLootTable() || lootable.getLootTable() == null) continue;
            String table = lootable.getLootTable().getKey().getKey();
            if (!tracked(table)) continue;
            addBlock(table, state.getX(), state.getY(), state.getZ());
        }
        for (Entity entity : chunk.getEntities()) checkEntity(entity);
        int cx = chunk.getX(), cz = chunk.getZ();
        long region = chunkKey(cx >> 5, cz >> 5);
        long[] bits = scanned.computeIfAbsent(region, k -> new long[16]);
        int index = ((cx & 31) << 5) | (cz & 31);
        synchronized (bits) {
            bits[index >> 6] |= 1L << (index & 63);
        }
        dirty = true;
        changed = true;
    }

    private void addBlock(String table, int x, int y, int z) {
        String id = "b:" + x + "," + y + "," + z;
        if (sources.putIfAbsent(id, new Source(table, x, y, z, false)) != null) return;
        byChunk.computeIfAbsent(chunkKey(x >> 4, z >> 4), k -> ConcurrentHashMap.newKeySet()).add(id);
        dirty = true;
        changed = true;
    }

    private void checkEntity(Entity entity) {
        if (entity.getWorld().getEnvironment() != World.Environment.NORMAL) return;
        String table = null;
        if (entity instanceof ElderGuardian && !entity.isDead()) table = ELDER;
        else if (entity instanceof Lootable lootable && lootable.hasLootTable() && lootable.getLootTable() != null)
            table = lootable.getLootTable().getKey().getKey();
        if (table == null || !tracked(table)) return;
        Location loc = entity.getLocation();
        String id = "e:" + entity.getUniqueId();
        if (sources.putIfAbsent(id, new Source(table, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), false)) == null) {
            dirty = true;
            changed = true;
        }
    }

    private void open(String id) {
        Source source = sources.get(id);
        if (source == null || source.opened) return;
        source.opened = true;
        dirty = true;
        changed = true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (!enabled || event.getWorld().getEnvironment() != World.Environment.NORMAL) return;
        for (Entity entity : event.getEntities()) checkEntity(entity);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLoot(LootGenerateEvent event) {
        if (!enabled) return;
        if (event.getInventoryHolder() instanceof Entity entity) {
            open("e:" + entity.getUniqueId());
            return;
        }
        Location loc = event.getLootContext().getLocation();
        if (loc == null) return;
        // 상자 위치는 블록 좌표 또는 블록 가운데
        open("b:" + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(EntityDeathEvent event) {
        if (enabled && event.getEntity() instanceof ElderGuardian) open("e:" + event.getEntity().getUniqueId());
    }

    /** 청크가 내려갈 때: 이벤트 없이 없어진 출처(부서진 수상한 모래, 솔질한 블록 등)를 확인 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onUnload(ChunkUnloadEvent event) {
        if (!enabled) return;
        Set<String> ids = byChunk.get(chunkKey(event.getChunk().getX(), event.getChunk().getZ()));
        if (ids == null) return;
        World world = event.getWorld();
        if (world.getEnvironment() != World.Environment.NORMAL) return;
        for (String id : ids) {
            Source s = sources.get(id);
            if (s == null || s.opened) continue;
            Block block = world.getBlockAt(s.x, s.y, s.z);
            if (!(block.getState(false) instanceof Lootable l) || !l.hasLootTable()) open(id);
        }
    }

    // ───────────────────────── 판단 ─────────────────────────

    private record Count(int total, int opened) {
        int remaining() {
            return total - opened;
        }
    }

    private Count count(String item) {
        List<String> patterns = itemTables.get(item);
        double half = BorderLogFeature.judgeHalf();
        double cx = BorderLogFeature.centerX(), cz = BorderLogFeature.centerZ();
        int total = 0, opened = 0;
        for (Source s : sources.values()) {
            if (Math.abs(s.x + 0.5 - cx) > half || Math.abs(s.z + 0.5 - cz) > half) continue;
            boolean match = false;
            for (String p : patterns) if (matches(p, s.table)) { match = true; break; }
            if (!match) continue;
            total++;
            if (s.opened) opened++;
        }
        return new Count(total, opened);
    }

    /** 판단 범위 청크 중 검사한 비율 (0~1) */
    public double coverage() {
        double half = BorderLogFeature.judgeHalf();
        double cx = BorderLogFeature.centerX(), cz = BorderLogFeature.centerZ();
        int x0 = (int) Math.floor((cx - half) / 16), x1 = (int) Math.floor((cx + half - 1) / 16);
        int z0 = (int) Math.floor((cz - half) / 16), z1 = (int) Math.floor((cz + half - 1) / 16);
        long total = (long) (x1 - x0 + 1) * (z1 - z0 + 1), done = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                long[] bits = scanned.get(chunkKey(x >> 5, z >> 5));
                if (bits == null) {
                    // 이 region 전체가 비어 있음: 건너뜀
                    int skip = Math.min(z1, ((z >> 5) << 5) + 31) - z;
                    z += skip;
                    continue;
                }
                int index = ((x & 31) << 5) | (z & 31);
                if ((bits[index >> 6] & (1L << (index & 63))) != 0) done++;
            }
        }
        return total == 0 ? 1 : (double) done / total;
    }

    private String name(String item) {
        return names.getOrDefault(item, item);
    }

    /** 판단 범위 안의 출처가 모두 열렸는지 확인하고 알림 / 자동 소진 처리 */
    public void evaluate() {
        if (!enabled) return;
        double coverage = -1;
        for (String item : itemTables.keySet()) {
            Count c = count(item);
            ItemState st = states.computeIfAbsent(item, k -> new ItemState());
            boolean exhausted = Exhaustion.isExhausted(item);
            if (st.auto && !exhausted) { // 콘솔이나 구조물 기반 복구로 이미 해제됨
                st.auto = false;
                dirty = true;
            }
            if (c.remaining() > 0) {
                if (st.suspected) {
                    st.suspected = false;
                    dirty = true;
                }
                if (st.auto && exhausted) {
                    Exhaustion.remove(item);
                    st.auto = false;
                    dirty = true;
                    report("[소진 복구] " + name(item) + " (" + item + "): 판단 범위 안에 새 출처 " + c.remaining() + "곳이 생겨 원래 재료로 돌아갑니다");
                    broadcast(name(item) + "을(를) 다시 구할 수 있게 되어 원래 재료로 돌아갑니다.");
                }
                continue;
            }
            if (exhausted || st.suspected) continue;
            if (coverage < 0) coverage = coverage();
            // 맵을 거의 검사하지 않았을 때(Chunky 전)는 판단하지 않음: 아는 출처가 적어 잘못 알릴 수 있음
            if (coverage < MIN_COVERAGE) continue;
            boolean full = coverage >= 0.9999;
            String scan = full ? "" : String.format(" (판단 범위 청크 중 %.1f%%만 검사됨)", coverage * 100);
            if (c.total() > 0 && full && certain.contains(item)) {
                Exhaustion.add(item);
                st.auto = true;
                dirty = true;
                report("[소진 자동 처리] " + name(item) + " (" + item + "): 판단 범위 안 출처 " + c.total()
                        + "곳이 모두 열렸습니다 → 이제 대체 재료가 필요합니다. 잘못이면 gss exhausted remove " + item);
                broadcast("맵의 " + name(item) + "이(가) 모두 나와서, 이제 강화에 대체 재료가 필요합니다. (이미 넣어 둔 양은 옮겨지지 않음)");
                continue;
            }
            st.suspected = true;
            dirty = true;
            String why;
            if (c.total() == 0) why = "판단 범위 안에서 출처를 하나도 찾지 못했습니다" + scan;
            else why = "판단 범위 안 출처 " + c.total() + "곳이 모두 열렸습니다" + scan
                    + (certain.contains(item) ? "" : ". 확률로 나오는 재료라 자동 처리하지 않습니다");
            report("[소진된 것 같음] " + name(item) + " (" + item + "): " + why + ". 확인 후 gss exhausted add " + item);
        }
    }

    private void report(String line) {
        Exhaustion.report(line);
    }

    private static void broadcast(String text) {
        Bukkit.broadcast(Component.text("[강화] " + text, NamedTextColor.GOLD));
    }

    /** gss exhausted status */
    public List<String> status() {
        List<String> out = new ArrayList<>();
        if (!enabled) {
            out.add("[GSS] 소진 자동 감지가 꺼져 있습니다 (exhaustion.auto.enabled)");
            return out;
        }
        double coverage = coverage();
        out.add(String.format("[GSS] 소진 자동 감지 (판단 범위 %d×%d, 검사한 청크 %.1f%%)",
                Math.round(BorderLogFeature.judgeHalf() * 2), Math.round(BorderLogFeature.judgeHalf() * 2), coverage * 100));
        for (String item : itemTables.keySet()) {
            Count c = count(item);
            ItemState st = states.get(item);
            String mark = Exhaustion.isExhausted(item) ? (st != null && st.auto ? " → 자동 소진됨" : " → 소진 처리됨")
                    : st != null && st.suspected ? " → 소진된 것 같음 (확인 필요)" : "";
            out.add(String.format("  %s: 출처 %d곳 중 %d곳 열림 (남은 곳 %d)%s%s", name(item), c.total(), c.opened(), c.remaining(),
                    certain.contains(item) ? " [자동 처리 대상]" : "", mark));
        }
        if (coverage < 0.9999) out.add("  ※ 판단 범위를 Chunky 로 다 생성해야 정확합니다 (이미 생성된 청크는 gss logs scan). "
                + Math.round(MIN_COVERAGE * 100) + "% 미만이면 알림·자동 처리를 하지 않고, 100% 여야 자동 처리합니다");
        return out;
    }

    // ───────────────────────── 저장 ─────────────────────────

    private String serialize() {
        StringBuilder b = new StringBuilder(sources.size() * 40 + 1024);
        b.append("# GSS 소진 감지 기록 (직접 고치지 마세요)\n");
        for (var e : states.entrySet()) {
            b.append("S|").append(e.getKey()).append('|').append(e.getValue().suspected ? 1 : 0).append('|').append(e.getValue().auto ? 1 : 0).append('\n');
        }
        for (var e : scanned.entrySet()) {
            long[] bits = e.getValue();
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(16 * 8);
            synchronized (bits) {
                for (long l : bits) buf.putLong(l);
            }
            b.append("C|").append(e.getKey()).append('|').append(Base64.getEncoder().encodeToString(buf.array())).append('\n');
        }
        for (var e : sources.entrySet()) {
            Source s = e.getValue();
            b.append("O|").append(e.getKey()).append('|').append(s.table).append('|').append(s.x).append('|').append(s.y).append('|')
                    .append(s.z).append('|').append(s.opened ? 1 : 0).append('\n');
        }
        return b.toString();
    }

    private void saveAsync() {
        dirty = false;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> writeFile(serialize()));
    }

    private synchronized void writeFile(String text) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            plugin.getLogger().warning("loot-sources.dat 저장 실패: " + e);
        }
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] p = line.split("\\|");
                try {
                    switch (p[0]) {
                        case "S" -> {
                            ItemState st = new ItemState();
                            st.suspected = p[2].equals("1");
                            st.auto = p[3].equals("1");
                            states.put(p[1], st);
                        }
                        case "C" -> {
                            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(Base64.getDecoder().decode(p[2]));
                            long[] bits = new long[16];
                            for (int i = 0; i < 16; i++) bits[i] = buf.getLong();
                            scanned.put(Long.parseLong(p[1]), bits);
                        }
                        case "O" -> {
                            int x = Integer.parseInt(p[3]), y = Integer.parseInt(p[4]), z = Integer.parseInt(p[5]);
                            sources.put(p[1], new Source(p[2], x, y, z, p[6].equals("1")));
                            if (p[1].startsWith("b:")) byChunk.computeIfAbsent(chunkKey(x >> 4, z >> 4), k -> ConcurrentHashMap.newKeySet()).add(p[1]);
                        }
                        default -> {
                        }
                    }
                } catch (RuntimeException ignored) {
                    // 깨진 줄은 건너뜀
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("loot-sources.dat 읽기 실패: " + e);
        }
    }

    /** 테스트·디버그용: 기록된 출처 수 */
    public int size() {
        return sources.size();
    }
}
