package dev.groupsurvival.gss.stats;

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent;
import dev.groupsurvival.gss.feature.ActivityLogFeature;
import dev.groupsurvival.gss.util.FileLog;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockCookEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerLevelChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.generator.structure.StructurePiece;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;

/**
 * 플레이어별 통계 (관리자 전용 파일, 플레이어에게는 보이지 않음).
 *   plugins/GroupSurvivalSystem/stats/<uuid>.yml        누적 값 (기계용)
 *   logs/플레이어/<닉네임>/통계.txt                       읽기 쉬운 요약 (나갈 때·5분마다·gss stats)
 *   logs/플레이어/<닉네임>/타임라인.log                   처음 해 본 일·중요한 사건
 *   logs/플레이어/<닉네임>/스폰.log                       스폰 지점 역사 (첫 스폰, 침대·정박기, 리스폰)
 *   logs/플레이어/<닉네임>/사망.log                       죽은 기록
 *   logs/플레이어/결산.txt                                 순위 (gss stats 결산)
 *   logs/히든/병굽기.log                                   히든 통계: 모닥불 병 굽기 (통계.txt·결산에는 안 나옴)
 *   logs/히든/히든결산.txt                                 히든 통계 순위 (gss stats 히든)
 */
public final class PlayerStatsFeature implements Listener, org.bukkit.command.CommandExecutor {

    private static final ZoneId KOREA = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String DIR = "플레이어/";

    private static volatile PlayerStatsFeature current;

    private final JavaPlugin plugin;
    private final FileLog log;
    private final IntSupplier day;
    private final Predicate<Location> safeZone;
    private final File dataDir;
    private final Path logRoot;
    private final int sampleTicks;
    private final double nearDistance;
    private final int afkSeconds;

    private final Map<UUID, PlayerStats> online = new ConcurrentHashMap<>();
    /** 같은 몸을 여러 번 열어도 한 번만 셈 (몸 주인 → 연 사람들) */
    private final Map<UUID, Set<UUID>> lootedBodies = new HashMap<>();
    /** 모닥불 위치 → 그 위에 올라간 유리병을 올린 사람 (올린 순서, 히든 통계용) */
    private final Map<Block, java.util.ArrayDeque<UUID>> campfireBottles = new HashMap<>();
    /** 메인 스레드에서 걸린 시간 (부하 확인용, gss stats 에 표시) */
    static final class Timer {
        long count, total, max;

        synchronized void add(long nanos) {
            count++;
            total += nanos;
            max = Math.max(max, nanos);
        }

        synchronized String show() {
            if (count == 0) return "아직 없음";
            return String.format("평균 %.3fms · 최대 %.3fms · %d번", total / 1e6 / count, max / 1e6, count);
        }

        synchronized void reset() {
            count = total = max = 0;
        }
    }

    private final Timer sampleTime = new Timer(), snapshotTime = new Timer(), saveTime = new Timer(), summaryTime = new Timer();
    private int samples;
    private int taskId = -1;

    public PlayerStatsFeature(JavaPlugin plugin, FileLog log, IntSupplier day, Predicate<Location> safeZone) {
        this.plugin = plugin;
        this.log = log;
        this.day = day;
        this.safeZone = safeZone;
        this.dataDir = new File(plugin.getDataFolder(), "stats");
        this.logRoot = plugin.getDataFolder().toPath().resolve("logs");
        var config = plugin.getConfig();
        this.sampleTicks = Math.max(20, config.getInt("stats.sample-seconds", 10) * 20);
        this.nearDistance = Math.max(1, config.getDouble("stats.near-distance", 48));
        this.afkSeconds = Math.max(30, config.getInt("stats.afk-minutes", 2) * 60);
        dataDir.mkdirs();
    }

    public static PlayerStatsFeature current() {
        return current;
    }

    public void start() {
        current = this;
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) begin(player, now, false); // /reload 등
        taskId = Bukkit.getScheduler().runTaskTimer(plugin, this::sample, sampleTicks, sampleTicks).getTaskId();
    }

    public void shutdown() {
        if (taskId != -1) Bukkit.getScheduler().cancelTask(taskId);
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerStats s = online.get(player.getUniqueId());
            if (s == null) continue;
            account(player, s, now);
            snapshot(player, s);
            s.longestSessionMs = Math.max(s.longestSessionMs, now - s.sessionStart);
            writeNow(s);
            writeSummaryNow(s);
        }
        online.clear();
        current = null;
    }

    // ───────────────────────── 저장 ─────────────────────────

    private File file(UUID id) {
        return new File(dataDir, id + ".yml");
    }

    private PlayerStats load(UUID id) {
        PlayerStats s = online.get(id);
        return s != null ? s : PlayerStats.load(file(id), id);
    }

    private void save(PlayerStats s) {
        long t0 = System.nanoTime();
        String yaml = s.toYaml();
        saveTime.add(System.nanoTime() - t0);
        File f = file(s.id);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> writeFile(f.toPath(), yaml));
    }

    private void writeNow(PlayerStats s) {
        writeFile(file(s.id).toPath(), s.toYaml());
    }

    private void writeFile(Path path, String text) {
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("통계 파일 저장 실패 (" + path.getFileName() + "): " + e);
        }
    }

    private String folder(PlayerStats s) {
        return DIR + FileLog.safeName(s.name.isEmpty() ? s.id.toString() : s.name) + "/";
    }

    private void timeline(PlayerStats s, String text) {
        log.write(folder(s) + "타임라인.log", FileLog.line(dayTag() + text));
    }

    private void spawnLog(PlayerStats s, String text) {
        log.write(folder(s) + "스폰.log", FileLog.line(dayTag() + text));
        timeline(s, text);
    }

    private String dayTag() {
        int d = day.getAsInt();
        return d <= 0 ? "(오픈 전) " : "(" + d + "일차) ";
    }

    // ───────────────────────── 접속 ─────────────────────────

    private PlayerStats begin(Player player, long now, boolean join) {
        PlayerStats s = load(player.getUniqueId());
        String oldName = s.name;
        s.name = player.getName();
        s.sessionStart = now;
        s.lastSample = now;
        s.idleSamples = 0;
        s.lastPos = "";
        s.combatQuit = false;
        s.kicked = false;
        online.put(s.id, s);
        if (!join) return s;
        boolean first = s.joins == 0;
        s.joins++;
        s.lastJoin = now;
        if (first) {
            s.firstJoin = now;
            Location loc = player.getLocation();
            s.firstSpawn = place(loc) + " · " + biome(loc);
            s.currentSpawn = "개인 스폰 " + place(loc);
            spawnLog(s, "첫 접속 · 처음 스폰된 곳 " + s.firstSpawn);
        } else if (!oldName.isEmpty() && !oldName.equals(s.name)) {
            timeline(s, "닉네임 변경 " + oldName + " → " + s.name);
        }
        timeline(s, "접속 (" + s.joins + "번째)");
        save(s);
        return s;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        begin(event.getPlayer(), System.currentTimeMillis(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKick(PlayerKickEvent event) {
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s != null) s.kicked = true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        PlayerStats s = online.remove(player.getUniqueId());
        lastView.remove(player.getUniqueId());
        if (s == null) return;
        long now = System.currentTimeMillis();
        account(player, s, now);
        snapshot(player, s);
        long session = now - s.sessionStart;
        s.longestSessionMs = Math.max(s.longestSessionMs, session);
        s.lastQuit = now;
        String how;
        if (s.combatQuit) {
            s.quitCombat++;
            how = "교전 중 종료";
        } else if (s.kicked) {
            s.quitKick++;
            how = "강제 퇴장";
        } else {
            s.quitNormal++;
            how = "종료";
        }
        timeline(s, "접속 " + how + " · 이번 접속 " + duration(session));
        save(s);
        writeSummary(s);
    }

    // ───────────────────────── 주기적으로 (기본 10초) ─────────────────────────

    private void sample() {
        long t0 = System.nanoTime();
        try {
            sampleNow();
        } finally {
            sampleTime.add(System.nanoTime() - t0);
        }
    }

    private void sampleNow() {
        long now = System.currentTimeMillis();
        samples++;
        int period = Math.max(1, 6000 / sampleTicks); // 약 5분마다 (사람마다 다른 차례에 나눠서)

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        Map<UUID, Long> dt = new HashMap<>();
        for (int i = 0; i < players.size(); i++) {
            Player player = players.get(i);
            PlayerStats s = online.get(player.getUniqueId());
            if (s == null) s = begin(player, now, false);
            dt.put(player.getUniqueId(), Math.min(60_000, Math.max(0, now - s.lastSample)));
            account(player, s, now);
            explore(player, s, now);
            firsts(player, s, now);
            // 일차가 바뀌어도 한꺼번에 하지 않음 (전원을 한 틱에 하면 끊김) → 사람마다 자기 차례에
            // 순서대로 고르게 나눔 (한 번에 접속자 수 / 30 명 정도만)
            if (Math.floorMod(samples + i, period) == 0) {
                snapshot(player, s);
                s.longestSessionMs = Math.max(s.longestSessionMs, now - s.sessionStart);
                save(s);
                writeSummary(s);
            }
        }
        // 함께 있었던 시간
        for (int i = 0; i < players.size(); i++) {
            Player a = players.get(i);
            if (a.isDead()) continue;
            for (int j = i + 1; j < players.size(); j++) {
                Player b = players.get(j);
                if (b.isDead() || a.getWorld() != b.getWorld()) continue;
                if (a.getLocation().distanceSquared(b.getLocation()) > nearDistance * nearDistance) continue;
                long d = Math.min(dt.getOrDefault(a.getUniqueId(), 0L), dt.getOrDefault(b.getUniqueId(), 0L));
                together(online.get(a.getUniqueId()), b, d);
                together(online.get(b.getUniqueId()), a, d);
            }
        }
    }

    private void together(PlayerStats s, Player other, long ms) {
        if (s == null || ms <= 0) return;
        s.nearMs.merge(other.getUniqueId(), ms, Long::sum);
        s.nearNames.put(other.getUniqueId(), other.getName());
    }

    /** 지난번 이후 흐른 시간을 플레이타임·시간대·잠수 등에 더함 */
    private void account(Player player, PlayerStats s, long now) {
        long dt = Math.min(60_000, Math.max(0, now - s.lastSample));
        s.lastSample = now;
        if (dt == 0) return;
        s.playMs += dt;
        s.dayMs.merge(day.getAsInt(), dt, Long::sum);
        ZonedDateTime t = ZonedDateTime.now(KOREA);
        s.hourMs[t.getHour()] += dt;
        if (t.getHour() < 6) s.latestNightMinute = Math.max(s.latestNightMinute, t.getHour() * 60 + t.getMinute());

        Location loc = player.getLocation();
        String pos = loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + "," + Math.round(loc.getYaw()) + "," + Math.round(loc.getPitch());
        if (pos.equals(s.lastPos)) s.idleSamples++;
        else s.idleSamples = 0;
        s.lastPos = pos;
        if ((long) s.idleSamples * sampleTicks / 20 >= afkSeconds) s.afkMs += dt;
        if (safeZone.test(loc)) s.safeZoneMs += dt;

        if (!player.isDead()) {
            s.aliveMs += dt;
            s.lifeMs += dt;
            s.longestAliveMs = Math.max(s.longestAliveMs, s.lifeMs);
        }
        s.maxLevel = Math.max(s.maxLevel, player.getLevel());
    }

    /** 위치 관련: 가장 먼 곳, 월드보더 끝, 높이, 바이옴, 구조물 */
    private void explore(Player player, PlayerStats s, long now) {
        if (player.isDead()) return;
        Location loc = player.getLocation();
        World world = loc.getWorld();
        if (world == null) return;
        if (world.getEnvironment() == World.Environment.NORMAL) {
            WorldBorder border = world.getWorldBorder();
            Location center = border.getCenter();
            double dx = Math.abs(loc.getX() - center.getX()), dz = Math.abs(loc.getZ() - center.getZ());
            double dist = Math.sqrt(dx * dx + dz * dz);
            if (dist > s.maxDistance) {
                s.maxDistance = dist;
                s.maxDistanceAt = place(loc);
            }
            double size = border.getSize();
            if (Math.max(dx, dz) >= size / 2 - 16 && size > s.borderEdgeSize + 1) {
                s.borderEdgeSize = size;
                timeline(s, "월드보더 끝에 도달 (보더 " + Math.round(size) + "×" + Math.round(size) + ") " + place(loc));
            }
        }
        int y = loc.getBlockY();
        if (y > s.maxY) {
            s.maxY = y;
            s.maxYAt = place(loc);
        }
        if (y < s.minY) {
            s.minY = y;
            s.minYAt = place(loc);
        }
        String biome = biome(loc);
        if (s.biomes.add(biome)) {
            if (s.biomes.size() > 1) timeline(s, "새 바이옴 " + biome + " (" + s.biomes.size() + "번째)");
        }
        try {
            for (GeneratedStructure generated : player.getChunk().getStructures()) {
                var key = io.papermc.paper.registry.RegistryAccess.registryAccess()
                        .getRegistry(io.papermc.paper.registry.RegistryKey.STRUCTURE).getKey(generated.getStructure());
                if (key == null || s.structures.containsKey(key.getKey())) continue;
                if (!inside(generated, loc)) continue;
                s.structures.put(key.getKey(), now);
                timeline(s, "구조물 처음 들어감: " + structureName(key.getKey()) + " " + place(loc));
            }
        } catch (RuntimeException ignored) {
            // 구조물 정보를 못 읽는 청크
        }
    }

    private static boolean inside(GeneratedStructure generated, Location loc) {
        double x = loc.getX(), y = loc.getY(), z = loc.getZ();
        for (StructurePiece piece : generated.getPieces()) {
            BoundingBox box = piece.getBoundingBox();
            if (box.clone().expand(0.5).contains(x, y, z)) return true;
        }
        return false;
    }

    private static final Map<String, Material[]> FIRSTS = new LinkedHashMap<>();

    static {
        FIRSTS.put("철", new Material[]{Material.RAW_IRON, Material.IRON_INGOT});
        FIRSTS.put("다이아몬드", new Material[]{Material.DIAMOND});
        FIRSTS.put("흑요석", new Material[]{Material.OBSIDIAN});
        FIRSTS.put("블레이즈 막대기", new Material[]{Material.BLAZE_ROD});
        FIRSTS.put("엔더 진주", new Material[]{Material.ENDER_PEARL});
        FIRSTS.put("고대 잔해", new Material[]{Material.ANCIENT_DEBRIS});
        FIRSTS.put("네더라이트 주괴", new Material[]{Material.NETHERITE_INGOT});
        FIRSTS.put("불사의 토템", new Material[]{Material.TOTEM_OF_UNDYING});
        FIRSTS.put("겉날개", new Material[]{Material.ELYTRA});
    }

    /** 처음 가진 아이템 (인벤토리 확인) */
    private void firsts(Player player, PlayerStats s, long now) {
        if (s.firsts.size() >= FIRSTS.size()) return;
        Set<Material> have = new HashSet<>();
        for (ItemStack item : player.getInventory().getContents()) {
            if (item != null) have.add(item.getType());
        }
        for (var e : FIRSTS.entrySet()) {
            if (s.firsts.containsKey(e.getKey())) continue;
            for (Material m : e.getValue()) {
                if (have.contains(m)) {
                    s.firsts.put(e.getKey(), now);
                    s.firstsPlay.put(e.getKey(), playNow(s, now));
                    timeline(s, "처음 얻음: " + e.getKey() + " (플레이 " + duration(s.playMs) + " 만에)");
                    break;
                }
            }
        }
    }

    // ───────────────────────── 스폰 ─────────────────────────

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSetSpawn(PlayerSetSpawnEvent event) {
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s == null) return;
        Location loc = event.getLocation();
        String what;
        if (loc == null) {
            what = "스폰 지점 사라짐 (" + cause(event.getCause()) + ")";
        } else {
            Block block = loc.getBlock();
            String kind;
            if (Tag.BEDS.isTagged(block.getType())) {
                String color = ActivityLogFeature.bedColor(block.getType());
                kind = (color != null ? color + " " : "") + "침대";
            } else if (block.getType() == Material.RESPAWN_ANCHOR) {
                kind = "리스폰 정박기";
            } else {
                kind = cause(event.getCause());
            }
            what = kind + " " + place(loc);
        }
        if (what.equals(s.currentSpawn)) return; // 같은 침대에서 또 잔 것
        s.currentSpawn = what;
        s.spawnSets++;
        spawnLog(s, "스폰 지점 변경 → " + what);
    }

    private static String cause(PlayerSetSpawnEvent.Cause cause) {
        return switch (cause) {
            case BED -> "침대";
            case RESPAWN_ANCHOR -> "리스폰 정박기";
            case PLAYER_RESPAWN -> "리스폰 (침대·정박기 없음)";
            case COMMAND -> "명령어";
            case PLUGIN -> "플러그인";
            default -> "알 수 없음";
        };
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s == null) return;
        Location loc = event.getRespawnLocation();
        if (event.getRespawnReason() == PlayerRespawnEvent.RespawnReason.END_PORTAL) {
            timeline(s, "엔드에서 돌아옴 → " + place(loc));
            return;
        }
        if (event.getRespawnReason() != PlayerRespawnEvent.RespawnReason.DEATH) return;
        s.respawns++;
        String where = event.isBedSpawn() ? "침대" : event.isAnchorSpawn() ? "리스폰 정박기" : "개인 스폰";
        spawnLog(s, "리스폰 (" + where + ") " + place(loc));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorld(PlayerChangedWorldEvent event) {
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s == null) return;
        World.Environment env = event.getPlayer().getWorld().getEnvironment();
        long now = System.currentTimeMillis();
        if (env == World.Environment.NETHER && s.firstNether == 0) {
            s.firstNether = now;
            s.firstsPlay.put("네더", playNow(s, now));
            timeline(s, "처음 네더 입장 (플레이 " + duration(playNow(s, now)) + " 만에)");
        } else if (env == World.Environment.THE_END && s.firstEnd == 0) {
            s.firstEnd = now;
            s.firstsPlay.put("엔드", playNow(s, now));
            timeline(s, "처음 엔드 입장 (플레이 " + duration(playNow(s, now)) + " 만에)");
        }
    }

    // ───────────────────────── 전투·생존 ─────────────────────────

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getPlayer();
        PlayerStats s = online.get(player.getUniqueId());
        if (s == null) return;
        long now = System.currentTimeMillis();
        account(player, s, now);
        s.deaths++;
        long life = s.lifeMs;
        s.lifeMs = 0;
        var source = event.getDamageSource();
        Entity causing = source.getCausingEntity();
        Player killer = player.getKiller();
        if (killer == null && causing instanceof Player p && !p.equals(player)) killer = p;
        String type = damageName(source.getDamageType().getKey().getKey());
        String by = killer != null ? killer.getName()
                : causing != null && !causing.equals(player) ? causing.getType().getKey().getKey() : "";
        String line = "사망 #" + s.deaths + " · 원인 " + type + (by.isEmpty() ? "" : " (" + by + ")")
                + " · 이번 목숨 " + duration(life) + " · 레벨 " + player.getLevel() + " · " + place(player.getLocation());
        log.write(folder(s) + "사망.log", FileLog.line(dayTag() + line));
        timeline(s, line);
        if (killer != null) {
            s.pvpDeaths++;
            pvpKill(killer, s.name);
        }
        save(s);
    }

    private void pvpKill(Player killer, String victim) {
        PlayerStats k = online.get(killer.getUniqueId());
        if (k == null) return;
        k.pvpKills++;
        k.killedPlayers.merge(victim, 1, Integer::sum);
        if (k.firstPvpKill == 0) {
            k.firstPvpKill = System.currentTimeMillis();
            timeline(k, "처음으로 플레이어 처치: " + victim);
        } else {
            timeline(k, "플레이어 처치: " + victim + " (" + k.pvpKills + "번째)");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTotem(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        PlayerStats s = online.get(player.getUniqueId());
        if (s == null) return;
        s.totems++;
        timeline(s, "불사의 토템 발동 (" + s.totems + "번째) " + place(player.getLocation()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFall(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.FALL || !(event.getEntity() instanceof Player player)) return;
        if (event.getFinalDamage() >= player.getHealth() + player.getAbsorptionAmount()) return; // 죽는 낙하는 제외
        PlayerStats s = online.get(player.getUniqueId());
        if (s == null) return;
        double fall = player.getFallDistance();
        if (fall > s.maxFallSurvived) {
            s.maxFallSurvived = fall;
            if (fall >= 40) timeline(s, "높은 곳에서 떨어지고도 살아남음 (" + Math.round(fall) + "칸) " + place(player.getLocation()));
        }
    }

    // ───────────────────────── 성장 ─────────────────────────

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        if (event.getAdvancement().getDisplay() == null) return; // 레시피 해금 등
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s == null) return;
        s.advancements++;
        timeline(s, "도전과제 달성: " + event.getAdvancement().getKey().getKey() + " (" + s.advancements + "번째)");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLevel(PlayerLevelChangeEvent event) {
        PlayerStats s = online.get(event.getPlayer().getUniqueId());
        if (s == null) return;
        int level = event.getNewLevel();
        if (level > s.maxLevel) {
            for (int mark : new int[]{30, 50, 100}) {
                if (s.maxLevel < mark && level >= mark) timeline(s, "처음으로 레벨 " + mark + " 달성");
            }
            s.maxLevel = level;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            PlayerStats s = online.get(id);
            if (s != null) s.chats++;
        });
    }

    // ───────────────────────── 다른 기능에서 알려 주는 것 ─────────────────────────

    /** 강화 성공 (UpgradeFeature) */
    public static void upgraded(Player player, String text) {
        PlayerStatsFeature f = current;
        if (f == null) return;
        PlayerStats s = f.online.get(player.getUniqueId());
        if (s == null) return;
        s.upgrades.add(ZonedDateTime.now(KOREA).format(WHEN) + " " + text);
        f.timeline(s, "강화: " + text);
    }

    /** 교전 중 접속 종료로 몸이 남음 (OfflineBodyFeature, 나가기 이벤트보다 먼저) */
    public static void bodyCreated(Player player) {
        PlayerStatsFeature f = current;
        if (f == null) return;
        PlayerStats s = f.online.get(player.getUniqueId());
        if (s == null) return;
        s.combatQuit = true;
        s.bodies++;
        f.timeline(s, "교전 중 접속 종료 → 잠든 몸이 남음 " + place(player.getLocation()));
    }

    /** 남의 잠든 몸을 열어 봄 */
    public static void bodyLooted(UUID owner, String ownerName, Player looter) {
        PlayerStatsFeature f = current;
        if (f == null || owner.equals(looter.getUniqueId())) return;
        if (!f.lootedBodies.computeIfAbsent(owner, k -> new HashSet<>()).add(looter.getUniqueId())) return;
        PlayerStats l = f.online.get(looter.getUniqueId());
        if (l != null) {
            l.lootedOthers++;
            f.timeline(l, ownerName + "의 잠든 몸을 뒤짐");
        }
        PlayerStats o = f.load(owner);
        o.bodiesLooted++;
        if (o.name.isEmpty()) o.name = ownerName;
        f.timeline(o, "잠든 몸이 " + looter.getName() + "에게 뒤져짐");
        f.save(o);
    }

    /** 잠든 몸이 죽음 */
    public static void bodyKilled(UUID owner, String ownerName, Player killer) {
        PlayerStatsFeature f = current;
        if (f == null) return;
        f.lootedBodies.remove(owner);
        PlayerStats o = f.load(owner);
        if (o.name.isEmpty()) o.name = ownerName;
        o.bodiesKilled++;
        if (killer != null) {
            o.pvpDeaths++;
            f.pvpKill(killer, ownerName);
        }
        f.timeline(o, "잠든 몸이 죽음" + (killer != null ? " (" + killer.getName() + ")" : ""));
        f.save(o);
    }

    /** 잠든 몸을 다시 찾음 (몸이 안전하게 남아 있었음) */
    public static void bodyRecovered(UUID owner) {
        PlayerStatsFeature f = current;
        if (f != null) f.lootedBodies.remove(owner);
    }

    // ───────────────────────── 히든 통계: 모닥불 병 굽기 ─────────────────────────

    private static boolean isCampfire(Material m) {
        return m == Material.CAMPFIRE || m == Material.SOUL_CAMPFIRE;
    }

    private static int bottlesOn(Block block) {
        if (!(block.getState(false) instanceof org.bukkit.block.Campfire campfire)) return 0;
        int n = 0;
        for (int i = 0; i < campfire.getSize(); i++) {
            ItemStack item = campfire.getItem(i);
            if (item != null && item.getType() == Material.GLASS_BOTTLE) n++;
        }
        return n;
    }

    /** 모닥불에 유리병을 올림 → 다음 틱에 실제로 올라갔는지 보고 올린 사람을 기억 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onCampfireBottle(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        if (event.getItem() == null || event.getItem().getType() != Material.GLASS_BOTTLE) return;
        Block block = event.getClickedBlock();
        if (!isCampfire(block.getType())) return;
        int before = bottlesOn(block);
        UUID id = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!isCampfire(block.getType())) return;
            int after = bottlesOn(block);
            if (after <= before) return;
            java.util.ArrayDeque<UUID> queue = campfireBottles.computeIfAbsent(block, k -> new java.util.ArrayDeque<>());
            while (queue.size() > before) queue.pollLast(); // 불이 꺼지거나 부서져 사라진 병은 지움
            for (int i = before; i < after; i++) queue.addLast(id);
        });
    }

    /** 유리병이 다 구워져 튀어나옴 → 올린 사람의 히든 통계 +1, 로그 한 줄 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCampfireCook(BlockCookEvent event) {
        if (event.getSource().getType() != Material.GLASS_BOTTLE || !isCampfire(event.getBlock().getType())) return;
        java.util.ArrayDeque<UUID> queue = campfireBottles.get(event.getBlock());
        UUID id = queue == null ? null : queue.pollFirst();
        if (queue != null && queue.isEmpty()) campfireBottles.remove(event.getBlock());
        if (id == null) return;
        PlayerStats s = load(id);
        s.hiddenBottlesBaked++;
        log.write("히든/병굽기.log", FileLog.line(dayTag() + (s.name.isEmpty() ? id.toString() : s.name)
                + " 모닥불에 병을 구움 (누적 " + s.hiddenBottlesBaked + "번) " + place(event.getBlock().getLocation())));
        if (!online.containsKey(id)) save(s);
    }

    /** gss stats 히든: 히든 통계 순위 */
    private String hiddenRanking() {
        List<PlayerStats> list = new ArrayList<>();
        long total = 0;
        for (PlayerStats s : all()) {
            total += s.hiddenBottlesBaked;
            if (s.hiddenBottlesBaked > 0) list.add(s);
        }
        list.sort(Comparator.comparingInt((PlayerStats s) -> s.hiddenBottlesBaked).reversed());
        StringBuilder b = new StringBuilder();
        b.append("■ 히든 통계 (").append(ZonedDateTime.now(KOREA).format(WHEN)).append(" 기준)\n");
        b.append("\n[모닥불에 병 구운 횟수] 전체 ").append(total).append("번\n");
        if (list.isEmpty()) b.append("  (없음)\n");
        for (int i = 0; i < list.size(); i++) {
            b.append("  ").append(i + 1).append(". ").append(list.get(i).name).append(" — ").append(list.get(i).hiddenBottlesBaked).append("번\n");
        }
        return b.toString();
    }

    // ───────────────────────── 바닐라 통계 스냅숏 ─────────────────────────

    private static final String[][] ORES = {
            {"diamond", "DIAMOND_ORE", "DEEPSLATE_DIAMOND_ORE"},
            {"iron", "IRON_ORE", "DEEPSLATE_IRON_ORE"},
            {"gold", "GOLD_ORE", "DEEPSLATE_GOLD_ORE", "NETHER_GOLD_ORE"},
            {"coal", "COAL_ORE", "DEEPSLATE_COAL_ORE"},
            {"copper", "COPPER_ORE", "DEEPSLATE_COPPER_ORE"},
            {"redstone", "REDSTONE_ORE", "DEEPSLATE_REDSTONE_ORE"},
            {"lapis", "LAPIS_ORE", "DEEPSLATE_LAPIS_ORE"},
            {"emerald", "EMERALD_ORE", "DEEPSLATE_EMERALD_ORE"},
            {"quartz", "NETHER_QUARTZ_ORE"},
            {"debris", "ANCIENT_DEBRIS"},
    };

    private static final Map<String, String> ORE_NAMES = Map.of("diamond", "다이아몬드", "iron", "철", "gold", "금",
            "coal", "석탄", "copper", "구리", "redstone", "레드스톤", "lapis", "청금석", "emerald", "에메랄드",
            "quartz", "네더 석영", "debris", "고대 잔해");

    private static final Map<String, String> MOVE_NAMES = new LinkedHashMap<>();

    static {
        MOVE_NAMES.put("WALK_ONE_CM", "걷기");
        MOVE_NAMES.put("SPRINT_ONE_CM", "달리기");
        MOVE_NAMES.put("CROUCH_ONE_CM", "웅크려 걷기");
        MOVE_NAMES.put("SWIM_ONE_CM", "수영");
        MOVE_NAMES.put("WALK_ON_WATER_ONE_CM", "물 위 걷기");
        MOVE_NAMES.put("WALK_UNDER_WATER_ONE_CM", "물속 걷기");
        MOVE_NAMES.put("CLIMB_ONE_CM", "오르기");
        MOVE_NAMES.put("FALL_ONE_CM", "떨어진 거리");
        MOVE_NAMES.put("AVIATE_ONE_CM", "겉날개 비행");
        MOVE_NAMES.put("BOAT_ONE_CM", "보트");
        MOVE_NAMES.put("MINECART_ONE_CM", "광산 수레");
        MOVE_NAMES.put("HORSE_ONE_CM", "말");
        MOVE_NAMES.put("PIG_ONE_CM", "돼지");
        MOVE_NAMES.put("STRIDER_ONE_CM", "스트라이더");
        MOVE_NAMES.put("HAPPY_GHAST_ONE_CM", "행복한 가스트");
        MOVE_NAMES.put("NAUTILUS_ONE_CM", "앵무조개");
        MOVE_NAMES.put("FLY_ONE_CM", "날기");
    }

    private static Statistic stat(String name) {
        try {
            return Statistic.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long get(Player p, Statistic st) {
        if (st == null) return 0;
        try {
            return p.getStatistic(st);
        } catch (IllegalArgumentException e) {
            return 0;
        }
    }

    private static long get(Player p, Statistic st, Material m) {
        try {
            return p.getStatistic(st, m);
        } catch (IllegalArgumentException e) {
            return 0;
        }
    }

    /** 바닐라 통계를 읽어 저장 (접속 중일 때만 읽을 수 있음) */
    private void snapshot(Player p, PlayerStats s) {
        s.lastSnapshot = System.currentTimeMillis();
        long t0 = System.nanoTime();
        try {
            snapshotNow(p, s);
        } finally {
            snapshotTime.add(System.nanoTime() - t0);
        }
    }

    /** 바닐라 통계를 읽을 재료 목록 (처음 한 번만 만듦) */
    private static final class Mats {
        static final Material[] BLOCKS = filter(m -> m.isBlock());
        static final Material[] ITEMS = filter(m -> m.isItem());
        /** 놓을 수 있는 블록 아이템 (USE_ITEM = 놓은 수) */
        static final Material[] PLACEABLE = filter(m -> m.isItem() && m.isBlock());
        /** 먹는 아이템 (USE_ITEM = 먹은 수) */
        static final Material[] EDIBLE = filter(m -> m.isItem() && !m.isBlock() && m.isEdible());

        private static Material[] filter(Predicate<Material> keep) {
            return java.util.Arrays.stream(Material.values()).filter(m -> !m.isLegacy() && keep.test(m)).toArray(Material[]::new);
        }
    }

    private void snapshotNow(Player p, PlayerStats s) {
        Map<String, Long> v = new java.util.TreeMap<>();
        for (String move : MOVE_NAMES.keySet()) {
            long cm = get(p, stat(move));
            if (cm > 0) v.put("move." + move, cm);
        }
        for (String[] ore : ORES) {
            long n = 0;
            for (int i = 1; i < ore.length; i++) {
                Material m = Material.matchMaterial(ore[i]);
                if (m != null) n += get(p, Statistic.MINE_BLOCK, m);
            }
            if (n > 0) v.put("ore." + ore[0], n);
        }
        long mined = 0, placed = 0, crafted = 0, eaten = 0;
        for (Material m : Mats.BLOCKS) mined += get(p, Statistic.MINE_BLOCK, m);
        for (Material m : Mats.PLACEABLE) placed += get(p, Statistic.USE_ITEM, m);
        for (Material m : Mats.EDIBLE) eaten += get(p, Statistic.USE_ITEM, m);
        for (Material m : Mats.ITEMS) crafted += get(p, Statistic.CRAFT_ITEM, m);
        v.put("mined", mined);
        v.put("placed", placed);
        v.put("crafted", crafted);
        v.put("eaten", eaten);
        for (EntityType type : EntityType.values()) {
            if (!type.isAlive() || type == EntityType.PLAYER) continue;
            try {
                long n = p.getStatistic(Statistic.KILL_ENTITY, type);
                if (n > 0) v.put("kill." + type.getKey().getKey(), n);
            } catch (IllegalArgumentException ignored) {
            }
        }
        v.put("mob_kills", get(p, Statistic.MOB_KILLS));
        v.put("damage_dealt", get(p, Statistic.DAMAGE_DEALT));
        v.put("damage_taken", get(p, Statistic.DAMAGE_TAKEN));
        v.put("jumps", get(p, Statistic.JUMP));
        v.put("fish", get(p, Statistic.FISH_CAUGHT));
        v.put("trades", get(p, Statistic.TRADED_WITH_VILLAGER));
        v.put("enchants", get(p, Statistic.ITEM_ENCHANTED));
        v.put("sleeps", get(p, Statistic.SLEEP_IN_BED) + get(p, stat("SLEEP_IN_STRAW_BED")));
        v.put("animals_bred", get(p, Statistic.ANIMALS_BRED));
        s.vanilla.clear();
        s.vanilla.putAll(v);
    }

    /** 이동 거리 합 (m), 떨어진 거리·크리에이티브 비행 제외 */
    private static double travelMeters(PlayerStats s) {
        long cm = 0;
        for (var e : s.vanilla.entrySet()) {
            if (!e.getKey().startsWith("move.")) continue;
            if (e.getKey().equals("move.FALL_ONE_CM") || e.getKey().equals("move.FLY_ONE_CM")) continue;
            cm += e.getValue();
        }
        return cm / 100.0;
    }

    // ───────────────────────── 요약 (통계.txt) ─────────────────────────

    private void writeSummary(PlayerStats s) {
        long t0 = System.nanoTime();
        String text = summary(s);
        summaryTime.add(System.nanoTime() - t0);
        Path path = logRoot.resolve(folder(s) + "통계.txt");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> writeFile(path, text));
    }

    private void writeSummaryNow(PlayerStats s) {
        writeFile(logRoot.resolve(folder(s) + "통계.txt"), summary(s));
    }

    String summary(PlayerStats s) {
        StringBuilder b = new StringBuilder();
        b.append("■ ").append(s.name).append(" 통계 (").append(ZonedDateTime.now(KOREA).format(WHEN)).append(" 기준)\n");
        b.append("  UUID ").append(s.id).append('\n');

        b.append("\n[접속·플레이타임]\n");
        line(b, "처음 접속", when(s.firstJoin));
        line(b, "마지막 접속", when(s.lastJoin) + (online.containsKey(s.id) ? " (접속 중)" : " · 나감 " + when(s.lastQuit)));
        line(b, "접속 횟수", s.joins + "번 (평균 " + (s.joins == 0 ? "-" : duration(s.playMs / s.joins)) + ")");
        line(b, "총 플레이타임", duration(s.playMs));
        StringBuilder days = new StringBuilder();
        for (var e : s.dayMs.entrySet()) {
            if (!days.isEmpty()) days.append(" · ");
            days.append(e.getKey() <= 0 ? "오픈 전" : e.getKey() + "일차").append(' ').append(duration(e.getValue()));
        }
        line(b, "일차별", days.isEmpty() ? "-" : days.toString());
        line(b, "가장 긴 연속 접속", duration(s.longestSessionMs));
        int peak = 0;
        for (int h = 1; h < 24; h++) if (s.hourMs[h] > s.hourMs[peak]) peak = h;
        line(b, "주로 하는 시간대", s.playMs == 0 ? "-" : peak + "시~" + (peak + 1) + "시");
        line(b, "가장 늦은 새벽", s.latestNightMinute < 0 ? "없음" : String.format("%d시 %02d분", s.latestNightMinute / 60, s.latestNightMinute % 60));
        line(b, "잠수 시간", duration(s.afkMs) + percent(s.afkMs, s.playMs));
        line(b, "안전지대에 있던 시간", duration(s.safeZoneMs) + percent(s.safeZoneMs, s.playMs));
        line(b, "나간 방법", "정상 " + s.quitNormal + " · 교전 중 " + s.quitCombat + " · 강제 퇴장 " + s.quitKick);

        b.append("\n[스폰·탐험]\n");
        line(b, "처음 스폰된 곳", s.firstSpawn.isEmpty() ? "-" : s.firstSpawn);
        line(b, "지금 스폰 지점", s.currentSpawn.isEmpty() ? "-" : s.currentSpawn);
        line(b, "스폰 지점 바꾼 횟수", s.spawnSets + "번 (자세한 역사는 스폰.log)");
        line(b, "리스폰", s.respawns + "번");
        line(b, "처음 네더", s.firstNether == 0 ? "아직" : when(s.firstNether) + played(s, "네더"));
        line(b, "처음 엔드", s.firstEnd == 0 ? "아직" : when(s.firstEnd) + played(s, "엔드"));
        line(b, "중심에서 가장 먼 곳", Math.round(s.maxDistance) + "칸" + (s.maxDistanceAt.isEmpty() ? "" : " · " + s.maxDistanceAt));
        line(b, "월드보더 끝 도달", s.borderEdgeSize > 0 ? "있음 (보더 " + Math.round(s.borderEdgeSize) + ")" : "없음");
        if (s.maxY != Integer.MIN_VALUE) line(b, "가장 높은 곳", "y " + s.maxY + " · " + s.maxYAt);
        if (s.minY != Integer.MAX_VALUE) line(b, "가장 낮은 곳", "y " + s.minY + " · " + s.minYAt);
        line(b, "가 본 바이옴", s.biomes.size() + "개");
        if (!s.biomes.isEmpty()) b.append("      ").append(String.join(", ", s.biomes)).append('\n');
        line(b, "들어가 본 구조물", s.structures.size() + "종류");
        for (var e : s.structures.entrySet()) {
            b.append("      ").append(structureName(e.getKey())).append(" (").append(e.getKey()).append(") ").append(when(e.getValue())).append('\n');
        }
        line(b, "이동 거리", String.format("%.1f km", travelMeters(s) / 1000));
        for (var e : MOVE_NAMES.entrySet()) {
            long cm = s.vanilla("move." + e.getKey());
            if (cm >= 100) b.append("      ").append(e.getValue()).append(' ').append(meters(cm)).append('\n');
        }

        b.append("\n[전투·생존]\n");
        line(b, "사망", s.deaths + "번 (자세한 기록은 사망.log)");
        line(b, "지금 목숨", duration(s.lifeMs));
        line(b, "가장 오래 산 목숨", duration(s.longestAliveMs));
        line(b, "플레이어 처치", s.pvpKills + "번" + (s.killedPlayers.isEmpty() ? "" : " · " + s.killedPlayers));
        line(b, "플레이어에게 죽음", s.pvpDeaths + "번");
        if (s.firstPvpKill > 0) line(b, "첫 플레이어 처치", when(s.firstPvpKill));
        line(b, "몹 처치", s.vanilla("mob_kills") + "마리");
        List<Map.Entry<String, Long>> kills = new ArrayList<>();
        for (var e : s.vanilla.entrySet()) if (e.getKey().startsWith("kill.")) kills.add(e);
        kills.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        if (!kills.isEmpty()) {
            StringBuilder k = new StringBuilder();
            for (int i = 0; i < Math.min(8, kills.size()); i++) {
                if (i > 0) k.append(", ");
                k.append(kills.get(i).getKey().substring(5)).append(' ').append(kills.get(i).getValue());
            }
            b.append("      ").append(k).append('\n');
        }
        line(b, "준 피해 / 받은 피해", String.format("%.1f / %.1f 하트", s.vanilla("damage_dealt") / 20.0, s.vanilla("damage_taken") / 20.0));
        line(b, "잠든 몸", "남김 " + s.bodies + " · 뒤져짐 " + s.bodiesLooted + " · 죽음 " + s.bodiesKilled + " · 남의 몸 뒤짐 " + s.lootedOthers);
        line(b, "불사의 토템 발동", s.totems + "번");
        line(b, "살아남은 가장 높은 낙하", Math.round(s.maxFallSurvived) + "칸");

        b.append("\n[성장·생활]\n");
        if (s.firsts.isEmpty()) line(b, "처음 얻은 것", "-");
        for (var e : s.firsts.entrySet()) line(b, "처음 " + e.getKey(), when(e.getValue()) + played(s, e.getKey()));
        line(b, "도전과제", s.advancements + "개");
        line(b, "최고 레벨", String.valueOf(s.maxLevel));
        line(b, "강화", s.upgrades.isEmpty() ? "없음" : s.upgrades.size() + "번");
        for (String u : s.upgrades) b.append("      ").append(u).append('\n');
        line(b, "캔 블록 / 놓은 블록", s.vanilla("mined") + " / " + s.vanilla("placed"));
        StringBuilder ores = new StringBuilder();
        for (String[] ore : ORES) {
            long n = s.vanilla("ore." + ore[0]);
            if (n == 0) continue;
            if (!ores.isEmpty()) ores.append(", ");
            ores.append(ORE_NAMES.get(ore[0])).append(' ').append(n);
        }
        line(b, "캔 광석", ores.isEmpty() ? "-" : ores.toString());
        line(b, "만든 아이템", s.vanilla("crafted") + "개");
        line(b, "먹은 음식", s.vanilla("eaten") + "개");
        line(b, "마법 부여 / 주민 거래", s.vanilla("enchants") + " / " + s.vanilla("trades"));
        line(b, "낚시 / 동물 번식", s.vanilla("fish") + " / " + s.vanilla("animals_bred"));
        line(b, "점프 / 잠", s.vanilla("jumps") + " / " + s.vanilla("sleeps"));

        b.append("\n[관계]\n");
        line(b, "채팅", s.chats + "번");
        List<Map.Entry<UUID, Long>> near = new ArrayList<>(s.nearMs.entrySet());
        near.sort(Map.Entry.<UUID, Long>comparingByValue().reversed());
        if (near.isEmpty()) line(b, "가까이(" + Math.round(nearDistance) + "칸) 있었던 사람", "없음");
        else {
            line(b, "가까이(" + Math.round(nearDistance) + "칸) 있었던 사람", "");
            for (int i = 0; i < Math.min(10, near.size()); i++) {
                var e = near.get(i);
                b.append("      ").append(s.nearNames.getOrDefault(e.getKey(), "?")).append(' ').append(duration(e.getValue())).append('\n');
            }
        }
        b.append("\n(바닐라 통계는 접속 중일 때 5분마다·나갈 때 갱신)\n");
        return b.toString();
    }

    private static void line(StringBuilder b, String label, String value) {
        b.append("  ").append(label).append(": ").append(value).append('\n');
    }

    // ───────────────────────── 명령어 ─────────────────────────

    /** gss stats [닉네임|결산] */
    public void command(String[] args, Consumer<String> out) {
        if (args.length < 2) {
            out.accept("[GSS] 사용법: gss stats <닉네임>  (통계 요약, logs/플레이어/<닉네임>/통계.txt 갱신)");
            out.accept("[GSS]         gss stats 결산  (전체 순위 → logs/플레이어/결산.txt)");
            out.accept("[GSS]         gss stats bench [횟수]  (부하 측정)");
            out.accept("[GSS] 기록된 플레이어 " + all().size() + "명, 접속 중 " + online.size() + "명");
            out.accept("[GSS] 메인 스레드 사용 시간 (서버 켠 뒤, 한 틱 = 50ms)");
            out.accept("[GSS]   " + sampleTicks / 20 + "초마다 확인 (접속자 전체): " + sampleTime.show());
            out.accept("[GSS]   바닐라 통계 읽기 (1명): " + snapshotTime.show());
            out.accept("[GSS]   저장 내용 만들기 (1명): " + saveTime.show());
            out.accept("[GSS]   통계.txt 만들기 (1명): " + summaryTime.show());
            out.accept("[GSS]   파일 쓰기는 따로 스레드에서 하므로 렉과 관계없음");
            return;
        }
        if (args[1].equalsIgnoreCase("bench")) {
            bench(args.length >= 3 ? args[2] : "20", out);
            return;
        }
        if (args[1].equals("히든") || args[1].equalsIgnoreCase("hidden")) {
            String text = hiddenRanking();
            writeFile(logRoot.resolve("히든/히든결산.txt"), text);
            for (String l : text.split("\n")) out.accept(l);
            out.accept("[GSS] logs/히든/히든결산.txt 에 저장했습니다. (하나하나의 기록: logs/히든/병굽기.log)");
            return;
        }
        if (args[1].equals("결산") || args[1].equalsIgnoreCase("ranking")) {
            String text = ranking();
            writeFile(logRoot.resolve(DIR + "결산.txt"), text);
            for (String l : text.split("\n")) out.accept(l);
            out.accept("[GSS] logs/플레이어/결산.txt 에 저장했습니다.");
            return;
        }
        PlayerStats s = null;
        for (PlayerStats p : all()) {
            if (p.name.equalsIgnoreCase(args[1])) {
                s = p;
                break;
            }
        }
        if (s == null) {
            out.accept("[GSS] " + args[1] + " 의 통계가 없습니다 (한 번도 접속하지 않았거나 이름이 다름).");
            return;
        }
        refreshOnline(s);
        String text = summary(s);
        writeFile(logRoot.resolve(folder(s) + "통계.txt"), text);
        for (String l : text.split("\n")) out.accept(l);
        out.accept("[GSS] logs/" + folder(s) + "통계.txt 에 저장했습니다.");
    }

    /** 부하 측정: 접속자 전체에 대해 주기 작업을 n번 돌려 메인 스레드 시간을 잼 (기록은 바뀌지 않음, 파일은 실제로 씀) */
    private void bench(String arg, Consumer<String> out) {
        int n;
        try {
            n = Math.max(1, Math.min(1000, Integer.parseInt(arg)));
        } catch (NumberFormatException e) {
            out.accept("[GSS] 숫자를 입력하세요: gss stats bench [횟수]");
            return;
        }
        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (players.isEmpty()) {
            out.accept("[GSS] 접속한 플레이어가 없습니다.");
            return;
        }
        Timer sampleT = new Timer(), fullT = new Timer();
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            sampleNow();
            sampleT.add(System.nanoTime() - t0);
            t0 = System.nanoTime();
            for (Player p : players) {
                PlayerStats s = online.get(p.getUniqueId());
                if (s == null) continue;
                snapshotNow(p, s);
                save(s);
                writeSummary(s);
            }
            fullT.add(System.nanoTime() - t0);
        }
        // 파일 쓰기 스레드가 버티는지: 로그 줄 1000개를 한 번에 넣음
        long t0 = System.nanoTime();
        for (int i = 0; i < 1000; i++) log.write(DIR + "_bench.log", FileLog.line("부하 측정 " + i));
        long enqueue = System.nanoTime() - t0;
        out.accept("[GSS] 부하 측정 (" + players.size() + "명, " + n + "번)");
        out.accept("[GSS]   " + sampleTicks / 20 + "초마다 하는 확인 (전체): " + sampleT.show());
        out.accept("[GSS]   5분마다 하는 일을 전원 동시에 (최악): " + fullT.show());
        out.accept(String.format("[GSS]   로그 1000줄 넣기 (메인 스레드): %.3fms (실제 쓰기는 따로 스레드)", enqueue / 1e6));
        out.accept("[GSS]   참고: 한 틱 = 50ms. 평소 5분 작업은 사람마다 다른 차례에 나눠서 함");
    }

    // ───────────────────────── /통계 (플레이어용) ─────────────────────────

    private final Map<UUID, Long> lastView = new HashMap<>();

    /**
     * 자기 통계만, 익명성을 해치지 않는 것만 보여 줌.
     * 빼는 것: 좌표·스폰 위치·중심에서 거리·다른 플레이어 이름(처치한 사람, 함께 있던 사람)
     */
    @Override
    public boolean onCommand(org.bukkit.command.CommandSender sender, org.bukkit.command.Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("플레이어만 쓸 수 있습니다. 콘솔은 gss stats <닉네임>");
            return true;
        }
        long now = System.currentTimeMillis();
        Long last = lastView.get(player.getUniqueId());
        if (last != null && now - last < 3000) {
            player.sendMessage(net.kyori.adventure.text.Component.text("잠시 뒤에 다시 시도하세요.", net.kyori.adventure.text.format.NamedTextColor.GRAY));
            return true;
        }
        lastView.put(player.getUniqueId(), now);
        PlayerStats s = online.get(player.getUniqueId());
        if (s == null) s = begin(player, now, false);
        refreshOnline(s);
        for (var line : playerView(s)) player.sendMessage(line);
        return true;
    }

    private List<net.kyori.adventure.text.Component> playerView(PlayerStats s) {
        List<net.kyori.adventure.text.Component> out = new ArrayList<>();
        var gold = net.kyori.adventure.text.format.NamedTextColor.GOLD;
        out.add(net.kyori.adventure.text.Component.text("━━━━━━ 내 통계 ━━━━━━", gold, net.kyori.adventure.text.format.TextDecoration.BOLD));
        int today = day.getAsInt();
        long todayMs = s.dayMs.getOrDefault(today, 0L);
        out.add(row("플레이타임", duration(s.playMs) + (today > 0 ? " (" + today + "일차 " + duration(todayMs) + ")" : "")
                + " · 접속 " + s.joins + "번"));
        out.add(row("가장 긴 연속 접속", duration(s.longestSessionMs) + " · 잠수 " + duration(s.afkMs)));
        out.add(row("목숨", "지금 " + duration(s.lifeMs) + " · 최장 " + duration(s.longestAliveMs) + " · 사망 " + s.deaths + "번"));

        var kills = net.kyori.adventure.text.Component.text()
                .append(label("처치"))
                .append(value("플레이어 " + s.pvpKills + " · 몹 " + s.vanilla("mob_kills")));
        List<Map.Entry<String, Long>> mobs = new ArrayList<>();
        for (var e : s.vanilla.entrySet()) if (e.getKey().startsWith("kill.")) mobs.add(e);
        mobs.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        for (int i = 0; i < Math.min(3, mobs.size()); i++) {
            kills.append(value(i == 0 ? " (" : ", "))
                    .append(net.kyori.adventure.text.Component.translatable("entity.minecraft." + mobs.get(i).getKey().substring(5),
                            net.kyori.adventure.text.format.NamedTextColor.WHITE))
                    .append(value(" " + mobs.get(i).getValue() + (i == Math.min(3, mobs.size()) - 1 ? ")" : "")));
        }
        out.add(kills.build());

        StringBuilder move = new StringBuilder(String.format("%.1f km", travelMeters(s) / 1000));
        List<String> ways = new ArrayList<>();
        for (String key : new String[]{"WALK_ONE_CM", "SPRINT_ONE_CM", "SWIM_ONE_CM", "AVIATE_ONE_CM", "BOAT_ONE_CM", "HORSE_ONE_CM"}) {
            long cm = s.vanilla("move." + key);
            if (cm >= 100_000) ways.add(MOVE_NAMES.get(key) + " " + meters(cm));
        }
        if (!ways.isEmpty()) move.append(" (").append(String.join(", ", ways)).append(")");
        out.add(row("이동 거리", move.toString()));

        StringBuilder ores = new StringBuilder();
        for (String ore : new String[]{"diamond", "debris", "emerald", "gold", "iron"}) {
            long n = s.vanilla("ore." + ore);
            if (n == 0) continue;
            ores.append(ores.isEmpty() ? " (" : ", ").append(ORE_NAMES.get(ore)).append(' ').append(n);
        }
        if (!ores.isEmpty()) ores.append(")");
        out.add(row("캔 블록", s.vanilla("mined") + ores.toString() + " · 놓은 블록 " + s.vanilla("placed")));
        out.add(row("탐험", "바이옴 " + s.biomes.size() + "개 · 구조물 " + s.structures.size() + "종류"
                + (s.firstNether > 0 ? " · 네더 ✔" : "") + (s.firstEnd > 0 ? " · 엔드 ✔" : "")));
        out.add(row("성장", "도전과제 " + s.advancements + "개 · 최고 레벨 " + s.maxLevel + " · 강화 " + s.upgrades.size() + "번"));
        List<String> firsts = new ArrayList<>();
        for (String key : new String[]{"다이아몬드", "네더라이트 주괴", "겉날개"}) {
            Long play = s.firstsPlay.get(key);
            if (play != null) firsts.add(key + " " + duration(play));
        }
        Long nether = s.firstsPlay.get("네더");
        if (nether != null) firsts.add("네더 " + duration(nether));
        if (!firsts.isEmpty()) out.add(row("달성까지 플레이타임", String.join(" · ", firsts)));
        out.add(row("기타", "토템 " + s.totems + "번 · 버틴 낙하 " + Math.round(s.maxFallSurvived) + "칸 · 잠 " + s.vanilla("sleeps")
                + "번 · 점프 " + s.vanilla("jumps") + "번"));
        out.add(net.kyori.adventure.text.Component.text("좌표·다른 플레이어 정보는 표시되지 않습니다.", net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY));
        return out;
    }

    private static net.kyori.adventure.text.Component label(String text) {
        return net.kyori.adventure.text.Component.text(text + ": ", net.kyori.adventure.text.format.NamedTextColor.YELLOW);
    }

    private static net.kyori.adventure.text.Component value(String text) {
        return net.kyori.adventure.text.Component.text(text, net.kyori.adventure.text.format.NamedTextColor.WHITE);
    }

    private static net.kyori.adventure.text.Component row(String l, String v) {
        return net.kyori.adventure.text.Component.text().append(label(l)).append(value(v)).build();
    }

    private void refreshOnline(PlayerStats s) {
        Player p = Bukkit.getPlayer(s.id);
        if (p == null || !online.containsKey(s.id)) return;
        long now = System.currentTimeMillis();
        account(p, s, now);
        if (now - s.lastSnapshot >= 30_000) snapshot(p, s); // /통계 를 연달아 쳐도 30초에 한 번만 읽음
        s.longestSessionMs = Math.max(s.longestSessionMs, System.currentTimeMillis() - s.sessionStart);
    }

    /** 기록된 모든 플레이어 (접속 중이면 메모리의 값) */
    private List<PlayerStats> all() {
        List<PlayerStats> list = new ArrayList<>();
        File[] files = dataDir.listFiles((d, n) -> n.endsWith(".yml"));
        Set<UUID> seen = new HashSet<>();
        for (PlayerStats s : online.values()) {
            list.add(s);
            seen.add(s.id);
        }
        if (files != null) {
            for (File f : files) {
                try {
                    UUID id = UUID.fromString(f.getName().substring(0, f.getName().length() - 4));
                    if (seen.add(id)) list.add(PlayerStats.load(f, id));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return list;
    }

    private record Rank(String title, ToDoubleFunction<PlayerStats> value, java.util.function.Function<PlayerStats, String> show, boolean lowest) {
    }

    String ranking() {
        List<PlayerStats> list = all();
        for (PlayerStats s : list) refreshOnline(s);
        List<Rank> ranks = List.of(
                new Rank("플레이타임", s -> s.playMs, s -> duration(s.playMs), false),
                new Rank("가장 긴 연속 접속", s -> s.longestSessionMs, s -> duration(s.longestSessionMs), false),
                new Rank("가장 오래 산 목숨", s -> s.longestAliveMs, s -> duration(s.longestAliveMs), false),
                new Rank("많이 죽음", s -> s.deaths, s -> s.deaths + "번", false),
                new Rank("플레이어 처치", s -> s.pvpKills, s -> s.pvpKills + "번", false),
                new Rank("몹 처치", s -> s.vanilla("mob_kills"), s -> s.vanilla("mob_kills") + "마리", false),
                new Rank("중심에서 가장 멀리 간 사람", s -> s.maxDistance, s -> Math.round(s.maxDistance) + "칸", false),
                new Rank("이동 거리", PlayerStatsFeature::travelMeters, s -> String.format("%.1f km", travelMeters(s) / 1000), false),
                new Rank("다이아몬드 광석 캔 수", s -> s.vanilla("ore.diamond"), s -> s.vanilla("ore.diamond") + "개", false),
                new Rank("캔 블록", s -> s.vanilla("mined"), s -> s.vanilla("mined") + "개", false),
                new Rank("도전과제", s -> s.advancements, s -> s.advancements + "개", false),
                new Rank("가 본 바이옴", s -> s.biomes.size(), s -> s.biomes.size() + "개", false),
                new Rank("들어가 본 구조물", s -> s.structures.size(), s -> s.structures.size() + "종류", false),
                new Rank("살아남은 가장 높은 낙하", s -> s.maxFallSurvived, s -> Math.round(s.maxFallSurvived) + "칸", false),
                new Rank("불사의 토템", s -> s.totems, s -> s.totems + "번", false),
                new Rank("잠수왕", s -> s.afkMs, s -> duration(s.afkMs), false),
                new Rank("수다쟁이 (채팅)", s -> s.chats, s -> s.chats + "번", false),
                new Rank("가장 늦은 새벽", s -> s.latestNightMinute, s -> String.format("%d시 %02d분", s.latestNightMinute / 60, s.latestNightMinute % 60), false),
                new Rank("가장 빨리 다이아몬드 (플레이타임 기준)", s -> firstPlay(s, "다이아몬드"), s -> duration((long) firstPlay(s, "다이아몬드")), true),
                new Rank("가장 빨리 네더 (플레이타임 기준)", s -> firstPlay(s, "네더"), s -> duration((long) firstPlay(s, "네더")), true),
                new Rank("교전 중 접속 종료", s -> s.quitCombat, s -> s.quitCombat + "번", false));

        StringBuilder b = new StringBuilder();
        b.append("■ 결산 (").append(ZonedDateTime.now(KOREA).format(WHEN)).append(" 기준, 플레이어 ").append(list.size()).append("명)\n");
        for (Rank r : ranks) {
            List<PlayerStats> sorted = new ArrayList<>();
            for (PlayerStats s : list) {
                double v = r.value().applyAsDouble(s);
                if (v > 0) sorted.add(s);
            }
            Comparator<PlayerStats> cmp = Comparator.comparingDouble(r.value());
            sorted.sort(r.lowest() ? cmp : cmp.reversed());
            b.append("\n[").append(r.title()).append("]\n");
            if (sorted.isEmpty()) b.append("  (없음)\n");
            for (int i = 0; i < Math.min(5, sorted.size()); i++) {
                b.append("  ").append(i + 1).append(". ").append(sorted.get(i).name).append(" — ").append(r.show().apply(sorted.get(i))).append('\n');
            }
        }
        // 가장 오래 함께한 두 사람
        Map<String, Long> pairs = new HashMap<>();
        Map<UUID, String> names = new HashMap<>();
        for (PlayerStats s : list) names.put(s.id, s.name);
        for (PlayerStats s : list) {
            for (var e : s.nearMs.entrySet()) {
                String a = s.id.compareTo(e.getKey()) < 0 ? s.id + "|" + e.getKey() : e.getKey() + "|" + s.id;
                pairs.merge(a, e.getValue(), Math::max);
                names.putIfAbsent(e.getKey(), s.nearNames.getOrDefault(e.getKey(), "?"));
            }
        }
        List<Map.Entry<String, Long>> pairList = new ArrayList<>(pairs.entrySet());
        pairList.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        b.append("\n[가장 오래 붙어 다닌 두 사람]\n");
        if (pairList.isEmpty()) b.append("  (없음)\n");
        for (int i = 0; i < Math.min(5, pairList.size()); i++) {
            String[] ids = pairList.get(i).getKey().split("\\|");
            b.append("  ").append(i + 1).append(". ").append(names.getOrDefault(UUID.fromString(ids[0]), "?")).append(" & ")
                    .append(names.getOrDefault(UUID.fromString(ids[1]), "?")).append(" — ").append(duration(pairList.get(i).getValue())).append('\n');
        }
        return b.toString();
    }

    /** 그 일을 처음 하기까지의 플레이타임 (없으면 0 = 순위에서 빠짐) */
    private static double firstPlay(PlayerStats s, String key) {
        Long play = s.firstsPlay.get(key);
        return play == null ? 0 : Math.max(1, play);
    }

    /** 지금까지의 플레이타임 (마지막 확인 이후 흐른 시간 포함) */
    private static long playNow(PlayerStats s, long now) {
        return s.playMs + Math.min(60_000, Math.max(0, now - s.lastSample));
    }

    /** " (플레이 X 만에)" (기록이 없으면 빈 글자) */
    private static String played(PlayerStats s, String key) {
        Long play = s.firstsPlay.get(key);
        return play == null ? "" : " (플레이 " + duration(play) + " 만에)";
    }

    // ───────────────────────── 형식 ─────────────────────────

    static String duration(long ms) {
        long min = ms / 60_000;
        if (min < 1) return (ms / 1000) + "초";
        long h = min / 60, m = min % 60;
        if (h == 0) return m + "분";
        if (h < 24) return h + "시간 " + m + "분";
        return (h / 24) + "일 " + (h % 24) + "시간 " + m + "분";
    }

    private static String when(long ms) {
        return ms == 0 ? "-" : ZonedDateTime.ofInstant(Instant.ofEpochMilli(ms), KOREA).format(WHEN);
    }

    private static String percent(long part, long total) {
        return total <= 0 ? "" : String.format(" (%.0f%%)", part * 100.0 / total);
    }

    private static String meters(long cm) {
        return cm >= 100_000 ? String.format("%.2f km", cm / 100_000.0) : (cm / 100) + " m";
    }

    private static String place(Location loc) {
        if (loc == null) return "?";
        String world = loc.getWorld() == null ? "?" : switch (loc.getWorld().getEnvironment()) {
            case NETHER -> "네더";
            case THE_END -> "엔드";
            default -> "오버월드";
        };
        return world + " " + loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ();
    }

    private static String biome(Location loc) {
        try {
            return loc.getBlock().getBiome().getKey().getKey();
        } catch (RuntimeException e) {
            return "?";
        }
    }

    private static final Map<String, String> DAMAGE_NAMES = new HashMap<>();

    static {
        String[][] names = {
                {"player_attack", "플레이어 공격"}, {"mob_attack", "몹 공격"}, {"mob_attack_no_aggro", "몹 공격"},
                {"arrow", "화살"}, {"trident", "삼지창"}, {"mob_projectile", "투사체"}, {"fireball", "화염구"},
                {"fall", "낙하"}, {"lava", "용암"}, {"in_fire", "불"}, {"on_fire", "불탐"}, {"campfire", "모닥불"},
                {"hot_floor", "마그마 블록"}, {"drown", "익사"}, {"explosion", "폭발"}, {"player_explosion", "폭발"},
                {"bad_respawn_point", "침대·정박기 폭발"}, {"starve", "굶주림"}, {"out_of_world", "공허"},
                {"generic_kill", "/kill"}, {"magic", "마법"}, {"indirect_magic", "마법"}, {"wither", "시듦"},
                {"wither_skull", "위더 해골"}, {"freeze", "동사"}, {"sweet_berry_bush", "달콤한 열매 덤불"},
                {"cactus", "선인장"}, {"lightning_bolt", "번개"}, {"fly_into_wall", "벽에 부딪힘 (겉날개)"},
                {"outside_border", "월드보더 밖"}, {"in_wall", "블록에 끼임"}, {"falling_anvil", "모루"},
                {"falling_block", "떨어지는 블록"}, {"falling_stalactite", "종유석"}, {"stalagmite", "석순"},
                {"sonic_boom", "워든 음파"}, {"thorns", "가시"}, {"dragon_breath", "드래곤 브레스"},
                {"cramming", "끼임"}, {"fireworks", "폭죽"}, {"mace_smash", "철퇴"}, {"spear", "창"},
        };
        for (String[] n : names) DAMAGE_NAMES.put(n[0], n[1]);
    }

    private static String damageName(String key) {
        String name = DAMAGE_NAMES.get(key);
        return name == null ? key : name + " (" + key + ")";
    }

    private static final Map<String, String> STRUCTURE_NAMES = new LinkedHashMap<>();

    static {
        STRUCTURE_NAMES.put("village", "마을");
        STRUCTURE_NAMES.put("desert_pyramid", "사막 피라미드");
        STRUCTURE_NAMES.put("jungle_pyramid", "정글 사원");
        STRUCTURE_NAMES.put("igloo", "이글루");
        STRUCTURE_NAMES.put("swamp_hut", "마녀의 오두막");
        STRUCTURE_NAMES.put("pillager_outpost", "약탈자 전초기지");
        STRUCTURE_NAMES.put("mansion", "삼림 대저택");
        STRUCTURE_NAMES.put("monument", "바다 유적");
        STRUCTURE_NAMES.put("shipwreck", "난파선");
        STRUCTURE_NAMES.put("ocean_ruin", "해저 폐허");
        STRUCTURE_NAMES.put("buried_treasure", "묻힌 보물");
        STRUCTURE_NAMES.put("stronghold", "요새");
        STRUCTURE_NAMES.put("mineshaft", "폐광");
        STRUCTURE_NAMES.put("ruined_portal", "폐허가 된 차원문");
        STRUCTURE_NAMES.put("ancient_city", "고대 도시");
        STRUCTURE_NAMES.put("trail_ruins", "옛길 폐허");
        STRUCTURE_NAMES.put("trial_chambers", "시련의 회당");
        STRUCTURE_NAMES.put("fortress", "네더 요새");
        STRUCTURE_NAMES.put("bastion_remnant", "보루 잔해");
        STRUCTURE_NAMES.put("end_city", "엔드 도시");
        STRUCTURE_NAMES.put("nether_fossil", "네더 화석");
    }

    static String structureName(String key) {
        for (var e : STRUCTURE_NAMES.entrySet()) {
            if (key.startsWith(e.getKey())) return e.getValue();
        }
        return key.toLowerCase(Locale.ROOT);
    }
}
