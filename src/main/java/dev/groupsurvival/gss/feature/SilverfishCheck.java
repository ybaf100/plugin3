package dev.groupsurvival.gss.feature;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.ShulkerBox;
import org.bukkit.block.TrialSpawner;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Silverfish;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Merchant;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;

/**
 * 좀벌레 더블체크 (콘솔 gss silverfish [all]).
 * 정리 기능(SilverfishFeature)이 제대로 했는지 따로 다시 확인하고, 남은 것이 있으면 바로 정리하고 위치를 알려 줌.
 *   gss silverfish      → 지금 불러온 청크(모든 월드) + 접속 중인 플레이어
 *   gss silverfish all  → 저장된 모든 청크(지역 파일에 있는 것 전부, 모든 월드)를 하나씩 불러와 검사 (오래 걸림, 렉 적게 나눠서)
 * 찾는 것: 좀벌레, 벌레 먹은 블록, 좀벌레 스포너·시련 스포너, 벌레먹음 물약·화살·좀벌레 스폰 알(상자·셜커 상자 안·떨어진 아이템·
 * 액자·플레이어 인벤토리·엔더 상자), 벌레먹음 거래 주민, 벌레먹음 상태이상
 */
public final class SilverfishCheck {

    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final int SHOW = 5;

    private final JavaPlugin plugin;
    private final SilverfishFeature feature;
    private boolean running;

    /** 종류별 발견 수와 처음 몇 곳 위치 */
    private final Map<String, Integer> counts = new LinkedHashMap<>();
    private final Map<String, List<String>> places = new LinkedHashMap<>();

    public SilverfishCheck(JavaPlugin plugin, SilverfishFeature feature) {
        this.plugin = plugin;
        this.feature = feature;
    }

    public void command(String[] args, Consumer<String> out) {
        if (running) {
            out.accept("[GSS] 이미 좀벌레 검사 중입니다.");
            return;
        }
        boolean all = args.length >= 2 && args[1].equalsIgnoreCase("all");
        counts.clear();
        places.clear();
        for (String k : List.of("좀벌레", "벌레 먹은 블록", "좀벌레 스포너", "좀벌레 시련 스포너", "벌레먹음 아이템·좀벌레 알",
                "벌레먹음 거래 주민", "벌레먹음 상태이상")) counts.put(k, 0);
        running = true;
        long started = System.currentTimeMillis();
        long blocksBefore = feature.cleanedBlocks, spawnersBefore = feature.cleanedSpawners;
        checkPlayers();
        if (!all) {
            Deque<Chunk> queue = new ArrayDeque<>();
            for (World w : Bukkit.getWorlds()) queue.addAll(List.of(w.getLoadedChunks()));
            int total = queue.size();
            out.accept("[GSS] 좀벌레 검사: 불러온 청크 " + total + "개 + 접속 중인 플레이어 (전체 저장 청크는 gss silverfish all)");
            Bukkit.getScheduler().runTaskTimer(plugin, task -> {
                for (int i = 0; i < 40 && !queue.isEmpty(); i++) {
                    Chunk c = queue.poll();
                    if (c.isLoaded()) checkChunk(c);
                }
                if (queue.isEmpty()) {
                    task.cancel();
                    finish(total, started, blocksBefore, spawnersBefore, out);
                }
            }, 1L, 1L);
            return;
        }
        // 저장된 모든 청크: 월드마다 region/r.X.Z.mca 파일 → 그 안의 32×32 청크를 생성 안 하고 불러옴 (없으면 건너뜀)
        Deque<Object[]> regions = new ArrayDeque<>();
        for (World w : Bukkit.getWorlds()) {
            File[] files = new File(w.getWorldFolder(), "region").listFiles();
            if (files == null) continue;
            for (File f : files) {
                Matcher m = REGION.matcher(f.getName());
                if (m.matches() && f.length() > 0) regions.add(new Object[]{w, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))});
            }
        }
        int regionTotal = regions.size();
        out.accept("[GSS] 좀벌레 전체 검사 시작: 지역 파일 " + regionTotal + "개 (최대 " + regionTotal * 1024L
                + "청크, 생성 안 된 곳은 건너뜀). 끝나면 콘솔에 결과가 나옵니다.");
        final int[] cursor = {0}; // 지금 지역 안의 청크 번호 0~1023
        final Object[][] current = {regions.poll()};
        final int[] inFlight = {0}, loaded = {0}, regionsDone = {0}, nextReport = {Math.max(1, regionTotal / 10)};
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            int started2 = 0;
            while (current[0] != null && inFlight[0] < 32 && started2 < 256) {
                World w = (World) current[0][0];
                int cx = (int) current[0][1] * 32 + cursor[0] / 32, cz = (int) current[0][2] * 32 + cursor[0] % 32;
                if (++cursor[0] >= 1024) {
                    cursor[0] = 0;
                    current[0] = regions.poll();
                    regionsDone[0]++;
                }
                started2++;
                inFlight[0]++;
                w.getChunkAtAsync(cx, cz, false).whenComplete((chunk, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
                    inFlight[0]--;
                    if (chunk != null) {
                        loaded[0]++;
                        checkChunk(chunk);
                    }
                }));
            }
            if (regionsDone[0] >= nextReport[0] && regionTotal > 0) {
                out.accept("[GSS] 좀벌레 전체 검사 " + regionsDone[0] * 100 / regionTotal + "% (불러온 청크 " + loaded[0] + ", 발견 " + found() + ")");
                nextReport[0] += Math.max(1, regionTotal / 10);
            }
            if (current[0] == null && inFlight[0] == 0) {
                task.cancel();
                finish(loaded[0], started, blocksBefore, spawnersBefore, out);
            }
        }, 1L, 1L);
    }

    private int found() {
        return counts.values().stream().mapToInt(Integer::intValue).sum();
    }

    private void finish(int chunks, long started, long blocksBefore, long spawnersBefore, Consumer<String> out) {
        running = false;
        long sec = (System.currentTimeMillis() - started) / 1000;
        int total = found();
        List<String> lines = new ArrayList<>();
        lines.add("[GSS] 좀벌레 검사 끝: 청크 " + chunks + "개, 접속 중인 플레이어 " + Bukkit.getOnlinePlayers().size() + "명, " + sec + "초 → "
                + (total == 0 ? "✔ 이상 없음" : "✘ " + total + "개 발견 (바로 정리함)"));
        StringBuilder sb = new StringBuilder("  ");
        counts.forEach((k, v) -> sb.append(k).append(' ').append(v).append(" · "));
        lines.add(sb.substring(0, sb.length() - 3));
        places.forEach((k, list) -> {
            if (!list.isEmpty()) lines.add("  " + k + " 위치: " + String.join(", ", list) + (counts.get(k) > list.size() ? " …" : ""));
        });
        long newBlocks = feature.cleanedBlocks - blocksBefore, newSpawners = feature.cleanedSpawners - spawnersBefore;
        if (newBlocks + newSpawners > 0) {
            lines.add("  (참고: 검사하며 처음 불러온 청크는 불러오는 순간 자동 정리됨 - 벌레 먹은 블록 " + newBlocks + "개, 스포너 " + newSpawners
                    + "개. 위 수에는 그 뒤에도 남은 것만 셈)");
        }
        lines.forEach(out);
    }

    private void add(String kind, String where) {
        counts.merge(kind, 1, Integer::sum);
        List<String> list = places.computeIfAbsent(kind, k -> new ArrayList<>());
        if (list.size() < SHOW) list.add(where);
    }

    private static String at(World w, double x, double y, double z) {
        String dim = switch (w.getEnvironment()) {
            case NETHER -> "네더 ";
            case THE_END -> "엔드 ";
            default -> "";
        };
        return dim + (int) Math.floor(x) + " " + (int) Math.floor(y) + " " + (int) Math.floor(z);
    }

    // ───────────────────────── 청크 ─────────────────────────

    private void checkChunk(Chunk chunk) {
        World w = chunk.getWorld();
        // 벌레 먹은 블록 (팔레트에 있는지 먼저 빠르게 확인)
        boolean any = false;
        for (BlockData state : feature.infestedStates) {
            if (chunk.contains(state)) {
                any = true;
                break;
            }
        }
        if (any) {
            ChunkSnapshot snap = chunk.getChunkSnapshot(false, false, false);
            for (int y = w.getMinHeight(); y < w.getMaxHeight(); y++) {
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        if (SilverfishFeature.INFESTED.containsKey(snap.getBlockType(x, y, z))) {
                            add("벌레 먹은 블록", at(w, chunk.getX() * 16 + x, y, chunk.getZ() * 16 + z));
                            feature.replace(chunk.getBlock(x, y, z));
                        }
                    }
                }
            }
        }
        // 스포너, 상자 등
        for (BlockState state : chunk.getTileEntities()) {
            if (state instanceof CreatureSpawner spawner && SilverfishFeature.hasSilverfish(spawner)) {
                add("좀벌레 스포너", at(w, state.getX(), state.getY(), state.getZ()));
                feature.fixSpawner(spawner);
            } else if (state instanceof TrialSpawner trial && (SilverfishFeature.hasSilverfish(trial.getNormalConfiguration())
                    || SilverfishFeature.hasSilverfish(trial.getOminousConfiguration()))) {
                add("좀벌레 시련 스포너", at(w, state.getX(), state.getY(), state.getZ()));
                feature.fixTrialSpawner(trial);
            } else if (state instanceof Container container) {
                checkInventory(container.getInventory(), at(w, state.getX(), state.getY(), state.getZ()));
            }
        }
        // 엔티티 (엔티티가 불러와진 청크만)
        if (!chunk.isEntitiesLoaded()) return;
        for (Entity e : chunk.getEntities()) checkEntity(e);
    }

    private void checkEntity(Entity e) {
        String where = at(e.getWorld(), e.getX(), e.getY(), e.getZ());
        if (e instanceof Silverfish) {
            add("좀벌레", where);
            e.remove();
            return;
        }
        if (e instanceof Item item) {
            ItemStack stack = item.getItemStack();
            if (bad(stack)) {
                add("벌레먹음 아이템·좀벌레 알", where + " (떨어진 아이템)");
                if (stack.getType() == Material.SILVERFISH_SPAWN_EGG) item.remove();
                else {
                    SilverfishFeature.sanitize(stack);
                    item.setItemStack(stack);
                }
            }
        } else if (e instanceof ItemFrame frame) {
            ItemStack stack = frame.getItem();
            if (bad(stack)) {
                add("벌레먹음 아이템·좀벌레 알", where + " (액자)");
                frame.setItem(fixed(stack));
            }
        }
        if (e instanceof Merchant merchant && SilverfishFeature.hasInfestedTrade(merchant)) {
            add("벌레먹음 거래 주민", where);
            SilverfishFeature.fixMerchant(merchant);
        }
        if (e instanceof LivingEntity living && !(e instanceof Player) && living.hasPotionEffect(PotionEffectType.INFESTED)) {
            add("벌레먹음 상태이상", where);
            living.removePotionEffect(PotionEffectType.INFESTED);
        }
        if (e instanceof InventoryHolder holder && !(e instanceof Player)) { // 상자 수레, 호퍼 수레, 당나귀 등
            checkInventory(holder.getInventory(), where);
        }
    }

    /** 접속 중인 플레이어: 인벤토리, 엔더 상자, 상태이상 (이름은 적지 않음) */
    private void checkPlayers() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            checkInventory(p.getInventory(), "플레이어 인벤토리");
            checkInventory(p.getEnderChest(), "플레이어 엔더 상자");
            if (p.hasPotionEffect(PotionEffectType.INFESTED)) {
                add("벌레먹음 상태이상", "플레이어");
                p.removePotionEffect(PotionEffectType.INFESTED);
            }
        }
    }

    private void checkInventory(Inventory inv, String where) {
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack == null || stack.getType().isAir()) continue;
            if (bad(stack)) {
                add("벌레먹음 아이템·좀벌레 알", where);
                inv.setItem(i, fixed(stack));
            } else if (stack.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box) {
                boolean changed = false;
                Inventory inner = box.getInventory();
                for (int j = 0; j < inner.getSize(); j++) {
                    ItemStack s = inner.getItem(j);
                    if (s != null && bad(s)) {
                        add("벌레먹음 아이템·좀벌레 알", where + " (셜커 상자 안)");
                        inner.setItem(j, fixed(s));
                        changed = true;
                    }
                }
                if (changed) {
                    meta.setBlockState(box);
                    stack.setItemMeta(meta);
                    inv.setItem(i, stack);
                }
            }
        }
    }

    /** 벌레먹음 물약·화살이거나 좀벌레 스폰 알 */
    private static boolean bad(ItemStack stack) {
        if (stack == null) return false;
        if (stack.getType() == Material.SILVERFISH_SPAWN_EGG) return true;
        Material t = stack.getType();
        if (t != Material.POTION && t != Material.SPLASH_POTION && t != Material.LINGERING_POTION && t != Material.TIPPED_ARROW) return false;
        return stack.getItemMeta() instanceof PotionMeta meta && SilverfishFeature.isInfested(meta);
    }

    /** 정리한 아이템: 스폰 알은 없앰(null), 물약·화살은 다른 효과로 */
    private static ItemStack fixed(ItemStack stack) {
        if (stack.getType() == Material.SILVERFISH_SPAWN_EGG) return null;
        ItemStack copy = stack.clone();
        SilverfishFeature.sanitize(copy);
        return copy;
    }
}
