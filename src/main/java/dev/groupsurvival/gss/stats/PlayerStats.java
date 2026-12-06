package dev.groupsurvival.gss.stats;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 플레이어 한 명의 누적 통계 (plugins/GroupSurvivalSystem/stats/<uuid>.yml).
 * 시간은 모두 epoch 밀리초, 길이는 밀리초.
 */
final class PlayerStats {

    final UUID id;
    String name = "";

    // ── 접속·플레이타임
    long firstJoin, lastJoin, lastQuit;
    int joins;
    long playMs;
    /** 일차(0 = 오픈 전) → 플레이 시간 */
    final Map<Integer, Long> dayMs = new TreeMap<>();
    /** 한국시간 0~23시 → 플레이 시간 */
    final long[] hourMs = new long[24];
    long longestSessionMs;
    /** 새벽(0~6시)에 가장 늦게까지 있었던 시각 (분, -1 = 없음) */
    int latestNightMinute = -1;
    long afkMs;
    long safeZoneMs;
    int quitNormal, quitCombat, quitKick;

    // ── 스폰·위치
    String firstSpawn = "";
    String currentSpawn = "";
    int spawnSets;
    int respawns;
    long firstNether, firstEnd;
    double maxDistance;
    String maxDistanceAt = "";
    /** 끝에 닿아 본 가장 큰 월드보더 크기 */
    double borderEdgeSize;
    int maxY = Integer.MIN_VALUE, minY = Integer.MAX_VALUE;
    String maxYAt = "", minYAt = "";
    final TreeSet<String> biomes = new TreeSet<>();
    /** 구조물 키 → 처음 들어간 시각 */
    final Map<String, Long> structures = new LinkedHashMap<>();

    // ── 전투·생존
    int deaths;
    long aliveMs;
    /** 지금 목숨으로 살아 있는 시간 (죽으면 0) */
    long lifeMs;
    long longestAliveMs;
    int pvpKills, pvpDeaths;
    long firstPvpKill;
    /** 처치한 플레이어 이름 → 횟수 */
    final Map<String, Integer> killedPlayers = new TreeMap<>();
    int bodies, bodiesLooted, bodiesKilled, lootedOthers;
    int totems;
    double maxFallSurvived;

    // ── 성장
    /** 처음 얻은 아이템 이름 → 시각 */
    final Map<String, Long> firsts = new LinkedHashMap<>();
    /** 처음 얻은 아이템 이름·"네더"·"엔드" → 그때까지의 플레이타임 (밀리초) */
    final Map<String, Long> firstsPlay = new LinkedHashMap<>();
    int advancements;
    int maxLevel;
    final List<String> upgrades = new ArrayList<>();

    // ── 관계
    /** 다른 플레이어 UUID → 근처에 함께 있었던 시간 */
    final Map<UUID, Long> nearMs = new LinkedHashMap<>();
    /** 다른 플레이어 UUID → 마지막으로 본 이름 */
    final Map<UUID, String> nearNames = new LinkedHashMap<>();
    int chats;

    // ── 히든 통계 (통계.txt·결산에 나오지 않음, gss stats 히든 으로만 봄)
    /** 모닥불에 유리병을 구운 횟수 (다 구워져 튀어나와야 1회) */
    int hiddenBottlesBaked;

    /** 바닐라 통계 스냅숏 (나갈 때·주기적으로 갱신, 오프라인일 때 결산에 사용) */
    final Map<String, Long> vanilla = new TreeMap<>();

    // ── 저장하지 않는 값 (접속 중에만)
    transient long sessionStart;
    transient long lastSample;
    /** 마지막으로 바닐라 통계를 읽은 시각 */
    transient long lastSnapshot;
    transient String lastPos = "";
    transient int idleSamples;
    transient boolean combatQuit, kicked;
    transient boolean dirty;

    PlayerStats(UUID id) {
        this.id = id;
    }

    static PlayerStats load(File file, UUID id) {
        PlayerStats s = new PlayerStats(id);
        if (!file.exists()) return s;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        s.name = y.getString("name", "");
        s.firstJoin = y.getLong("join.first");
        s.lastJoin = y.getLong("join.last");
        s.lastQuit = y.getLong("join.last-quit");
        s.joins = y.getInt("join.count");
        s.playMs = y.getLong("play.total");
        ConfigurationSection days = y.getConfigurationSection("play.days");
        if (days != null) for (String k : days.getKeys(false)) s.dayMs.put(Integer.parseInt(k), days.getLong(k));
        List<Long> hours = y.getLongList("play.hours");
        for (int i = 0; i < Math.min(24, hours.size()); i++) s.hourMs[i] = hours.get(i);
        s.longestSessionMs = y.getLong("play.longest-session");
        s.latestNightMinute = y.getInt("play.latest-night", -1);
        s.afkMs = y.getLong("play.afk");
        s.safeZoneMs = y.getLong("play.safe-zone");
        s.quitNormal = y.getInt("quit.normal");
        s.quitCombat = y.getInt("quit.combat");
        s.quitKick = y.getInt("quit.kick");

        s.firstSpawn = y.getString("spawn.first", "");
        s.currentSpawn = y.getString("spawn.current", "");
        s.spawnSets = y.getInt("spawn.sets");
        s.respawns = y.getInt("spawn.respawns");
        s.firstNether = y.getLong("world.first-nether");
        s.firstEnd = y.getLong("world.first-end");
        s.maxDistance = y.getDouble("world.max-distance");
        s.maxDistanceAt = y.getString("world.max-distance-at", "");
        s.borderEdgeSize = y.getDouble("world.border-edge-size");
        s.maxY = y.getInt("world.max-y", Integer.MIN_VALUE);
        s.minY = y.getInt("world.min-y", Integer.MAX_VALUE);
        s.maxYAt = y.getString("world.max-y-at", "");
        s.minYAt = y.getString("world.min-y-at", "");
        s.biomes.addAll(y.getStringList("world.biomes"));
        ConfigurationSection st = y.getConfigurationSection("world.structures");
        if (st != null) for (String k : st.getKeys(false)) s.structures.put(k, st.getLong(k));

        s.deaths = y.getInt("combat.deaths");
        s.aliveMs = y.getLong("combat.alive");
        s.lifeMs = y.getLong("combat.life");
        s.longestAliveMs = y.getLong("combat.longest-alive");
        s.pvpKills = y.getInt("combat.pvp-kills");
        s.pvpDeaths = y.getInt("combat.pvp-deaths");
        s.firstPvpKill = y.getLong("combat.first-pvp-kill");
        ConfigurationSection kp = y.getConfigurationSection("combat.killed-players");
        if (kp != null) for (String k : kp.getKeys(false)) s.killedPlayers.put(k, kp.getInt(k));
        s.bodies = y.getInt("combat.bodies");
        s.bodiesLooted = y.getInt("combat.bodies-looted");
        s.bodiesKilled = y.getInt("combat.bodies-killed");
        s.lootedOthers = y.getInt("combat.looted-others");
        s.totems = y.getInt("combat.totems");
        s.maxFallSurvived = y.getDouble("combat.max-fall");

        ConfigurationSection f = y.getConfigurationSection("growth.firsts");
        if (f != null) for (String k : f.getKeys(false)) s.firsts.put(k, f.getLong(k));
        ConfigurationSection fp = y.getConfigurationSection("growth.firsts-play");
        if (fp != null) for (String k : fp.getKeys(false)) s.firstsPlay.put(k, fp.getLong(k));
        s.advancements = y.getInt("growth.advancements");
        s.maxLevel = y.getInt("growth.max-level");
        s.upgrades.addAll(y.getStringList("growth.upgrades"));

        ConfigurationSection near = y.getConfigurationSection("social.near");
        if (near != null) {
            for (String k : near.getKeys(false)) {
                try {
                    UUID other = UUID.fromString(k);
                    s.nearMs.put(other, near.getLong(k + ".ms"));
                    s.nearNames.put(other, near.getString(k + ".name", "?"));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        s.chats = y.getInt("social.chats");
        s.hiddenBottlesBaked = y.getInt("hidden.bottles-baked");

        ConfigurationSection v = y.getConfigurationSection("vanilla");
        if (v != null) for (String k : v.getKeys(false)) s.vanilla.put(k, v.getLong(k));
        return s;
    }

    /** 파일에 쓸 내용 (메인 스레드에서 만들고 쓰기는 따로) */
    String toYaml() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("name", name);
        y.set("join.first", firstJoin);
        y.set("join.last", lastJoin);
        y.set("join.last-quit", lastQuit);
        y.set("join.count", joins);
        y.set("play.total", playMs);
        for (var e : dayMs.entrySet()) y.set("play.days." + e.getKey(), e.getValue());
        List<Long> hours = new ArrayList<>();
        for (long h : hourMs) hours.add(h);
        y.set("play.hours", hours);
        y.set("play.longest-session", longestSessionMs);
        y.set("play.latest-night", latestNightMinute);
        y.set("play.afk", afkMs);
        y.set("play.safe-zone", safeZoneMs);
        y.set("quit.normal", quitNormal);
        y.set("quit.combat", quitCombat);
        y.set("quit.kick", quitKick);

        y.set("spawn.first", firstSpawn);
        y.set("spawn.current", currentSpawn);
        y.set("spawn.sets", spawnSets);
        y.set("spawn.respawns", respawns);
        y.set("world.first-nether", firstNether);
        y.set("world.first-end", firstEnd);
        y.set("world.max-distance", maxDistance);
        y.set("world.max-distance-at", maxDistanceAt);
        y.set("world.border-edge-size", borderEdgeSize);
        y.set("world.max-y", maxY);
        y.set("world.min-y", minY);
        y.set("world.max-y-at", maxYAt);
        y.set("world.min-y-at", minYAt);
        y.set("world.biomes", new ArrayList<>(biomes));
        for (var e : structures.entrySet()) y.set("world.structures." + e.getKey(), e.getValue());

        y.set("combat.deaths", deaths);
        y.set("combat.alive", aliveMs);
        y.set("combat.life", lifeMs);
        y.set("combat.longest-alive", longestAliveMs);
        y.set("combat.pvp-kills", pvpKills);
        y.set("combat.pvp-deaths", pvpDeaths);
        y.set("combat.first-pvp-kill", firstPvpKill);
        for (var e : killedPlayers.entrySet()) y.set("combat.killed-players." + e.getKey(), e.getValue());
        y.set("combat.bodies", bodies);
        y.set("combat.bodies-looted", bodiesLooted);
        y.set("combat.bodies-killed", bodiesKilled);
        y.set("combat.looted-others", lootedOthers);
        y.set("combat.totems", totems);
        y.set("combat.max-fall", maxFallSurvived);

        for (var e : firsts.entrySet()) y.set("growth.firsts." + e.getKey(), e.getValue());
        for (var e : firstsPlay.entrySet()) y.set("growth.firsts-play." + e.getKey(), e.getValue());
        y.set("growth.advancements", advancements);
        y.set("growth.max-level", maxLevel);
        y.set("growth.upgrades", upgrades);

        for (var e : nearMs.entrySet()) {
            y.set("social.near." + e.getKey() + ".ms", e.getValue());
            y.set("social.near." + e.getKey() + ".name", nearNames.getOrDefault(e.getKey(), "?"));
        }
        y.set("social.chats", chats);
        y.set("hidden.bottles-baked", hiddenBottlesBaked);

        for (var e : vanilla.entrySet()) y.set("vanilla." + e.getKey(), e.getValue());
        return y.saveToString();
    }

    long vanilla(String key) {
        return vanilla.getOrDefault(key, 0L);
    }
}
