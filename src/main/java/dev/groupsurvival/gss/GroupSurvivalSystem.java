package dev.groupsurvival.gss;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import dev.groupsurvival.gss.command.GssCommand;
import dev.groupsurvival.gss.effect.PermanentEffects;
import dev.groupsurvival.gss.feature.ActivityLogFeature;
import dev.groupsurvival.gss.feature.AnonymityFeature;
import dev.groupsurvival.gss.feature.AuthFeature;
import dev.groupsurvival.gss.feature.ClientCheckFeature;
import dev.groupsurvival.gss.feature.CommunicationFeature;
import dev.groupsurvival.gss.feature.DragonFeature;
import dev.groupsurvival.gss.feature.ElytraFeature;
import dev.groupsurvival.gss.feature.HandSwapActionFeature;
import dev.groupsurvival.gss.feature.NightVisionFeature;
import dev.groupsurvival.gss.feature.BorderLogFeature;
import dev.groupsurvival.gss.feature.GroupLogFeature;
import dev.groupsurvival.gss.feature.OfflineBodyFeature;
import dev.groupsurvival.gss.feature.PlayerHeadFeature;
import dev.groupsurvival.gss.feature.RandomSpawnFeature;
import dev.groupsurvival.gss.feature.SafeZoneFeature;
import dev.groupsurvival.gss.feature.ServerStateFeature;
import dev.groupsurvival.gss.feature.SilverfishFeature;
import dev.groupsurvival.gss.feature.WorldBorderFeature;
import dev.groupsurvival.gss.integration.LunarIntegration;
import dev.groupsurvival.gss.packet.AnonymityPacketListener;
import dev.groupsurvival.gss.packet.CompassTargetListener;
import dev.groupsurvival.gss.packet.HiddenWorlds;
import dev.groupsurvival.gss.packet.ReducedDebugInfoListener;
import dev.groupsurvival.gss.upgrade.UpgradeFeature;
import dev.groupsurvival.gss.util.FileLog;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.bukkit.Bukkit;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public final class GroupSurvivalSystem extends JavaPlugin {

    private final List<PacketListenerCommon> packetListeners = new ArrayList<>();
    private boolean apolloPresent;
    private FileLog fileLog;
    private UpgradeFeature upgrades;
    private OfflineBodyFeature offlineBodies;
    private BorderLogFeature borderLogs;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        addMissingConfig();
        fileLog = new FileLog(getDataFolder().toPath(), getLogger());
        apolloPresent = Bukkit.getPluginManager().isPluginEnabled("Apollo-Bukkit");

        HiddenWorlds hiddenWorlds = new HiddenWorlds(this);
        register(hiddenWorlds);

        PermanentEffects effects = new PermanentEffects(this);
        register(effects);

        NightVisionFeature nightVision = null;
        if (getConfig().getBoolean("night-vision.enabled", true)) {
            nightVision = new NightVisionFeature(this, fileLog);
            nightVision.attach(effects);
            Objects.requireNonNull(getCommand("nv")).setExecutor(nightVision);
        }

        if (getConfig().getBoolean("border-logs.enabled", true)) {
            borderLogs = new BorderLogFeature(this);
            register(borderLogs);
            getServer().getScheduler().runTask(this, borderLogs::scanLoaded);
        }
        upgrades = new UpgradeFeature(this, fileLog, effects, nightVision);
        register(upgrades);
        for (String command : new String[]{"강화", "체력강화", "성급함강화", "포화강화", "성급함"}) {
            Objects.requireNonNull(getCommand(command)).setExecutor(upgrades);
        }

        ElytraFeature elytra = new ElytraFeature(this, fileLog);
        register(elytra);

        WorldBorderFeature border = null;
        if (getConfig().getBoolean("world-border.enabled", true)) {
            border = new WorldBorderFeature(this, fileLog);
            border.start();
        }
        ServerStateFeature serverState = new ServerStateFeature(this, border);
        register(serverState);
        Objects.requireNonNull(getCommand("gss")).setExecutor(new GssCommand(elytra, upgrades, border, serverState, borderLogs));

        register(new DragonFeature(this));
        if (getConfig().getBoolean("silverfish.remove", true)) {
            SilverfishFeature silverfish = new SilverfishFeature(this);
            register(silverfish);
            silverfish.start();
        }
        register(new CommunicationFeature(this));
        register(new HandSwapActionFeature(this, fileLog));
        register(new ActivityLogFeature(fileLog));
        if (getConfig().getBoolean("random-spawn.enabled", true)) register(new RandomSpawnFeature(this));
        if (getConfig().getBoolean("auth.enabled", true)) {
            AuthFeature auth = new AuthFeature(this, fileLog);
            register(auth);
            Objects.requireNonNull(getCommand("인증")).setExecutor(auth);
        }
        PlayerHeadFeature heads = null;
        if (getConfig().getBoolean("player-head.enabled", true)) {
            heads = new PlayerHeadFeature(this);
            register(heads);
        }

        SafeZoneFeature safeZone = new SafeZoneFeature(this);
        register(safeZone);
        safeZone.setReadyUpgrades(upgrades::readyUpgradesForBar);
        safeZone.start();

        if (getConfig().getBoolean("group-log.enabled", true)) {
            new GroupLogFeature(this, fileLog,
                    getConfig().getBoolean("group-log.ignore-safe-zone", true) ? safeZone::isInZone : loc -> false).start();
        }
        if (getConfig().getBoolean("offline-body.enabled", true)) {
            offlineBodies = new OfflineBodyFeature(this, fileLog, safeZone::isInZone, heads);
            register(offlineBodies);
        }

        AnonymityFeature anonymity = new AnonymityFeature(this);
        register(anonymity);
        anonymity.start();

        if (getConfig().getBoolean("client-check.enabled", true)) {
            register(new ClientCheckFeature(this, apolloPresent));
        }

        // 패킷 리스너
        var events = PacketEvents.getAPI().getEventManager();
        packetListeners.add(events.registerListener(
                new AnonymityPacketListener(anonymity, this), PacketListenerPriority.NORMAL));

        if (getConfig().getBoolean("compass.point-to-origin", true)) {
            packetListeners.add(events.registerListener(
                    new CompassTargetListener(hiddenWorlds), PacketListenerPriority.HIGH));
        }
        if (getConfig().getBoolean("coordinates.reduced-debug-info", true)) {
            packetListeners.add(events.registerListener(
                    new ReducedDebugInfoListener(hiddenWorlds), PacketListenerPriority.HIGH));
        }

        if (apolloPresent && getConfig().getBoolean("lunar.enabled", true)) {
            try {
                LunarIntegration.apply(this, getConfig().getStringList("lunar.disabled-options"));
            } catch (Throwable t) {
                getLogger().warning("Lunar Client(Apollo) 설정 적용 실패: " + t);
            }
        } else if (!apolloPresent) {
            getLogger().warning("Apollo-Bukkit 플러그인이 없습니다. Lunar Client 모드 제한과 Lunar 감지가 비활성화됩니다.");
        }

        getLogger().info("Group Survival System 활성화 완료");
    }

    @Override
    public void onDisable() {
        if (upgrades != null) upgrades.closeAll();
        if (offlineBodies != null) offlineBodies.shutdown();
        if (borderLogs != null) borderLogs.save();
        if (PacketEvents.getAPI() != null) {
            for (PacketListenerCommon listener : packetListeners) {
                PacketEvents.getAPI().getEventManager().unregisterListener(listener);
            }
        }
        packetListeners.clear();
        if (fileLog != null) fileLog.close();
    }

    private void register(Listener listener) {
        getServer().getPluginManager().registerEvents(listener, this);
    }

    /**
     * 플러그인을 업데이트해도 서버의 config.yml 은 덮어쓰지 않으므로, 새 버전에서 생긴 설정 항목은
     * 기본값으로 채워 넣고 저장함 (이미 있는 값은 건드리지 않음).
     * 재료표(steps)·도전과제 조건(advancements)은 통째로 하나로 봄: 이미 있으면 안에 아무것도 섞어 넣지 않음.
     */
    private void addMissingConfig() {
        var config = getConfig();
        var defaults = config.getDefaults();
        if (defaults == null) return;
        java.util.List<String> added = new java.util.ArrayList<>();
        boolean migrated = migrateOldHealthSteps(config);
        // 처음부터 있던 재료표만 "사용자가 정한 표"로 봄 (없던 표는 통째로 새로 넣음)
        java.util.Set<String> existing = new java.util.HashSet<>();
        for (String key : defaults.getKeys(true)) {
            String atomic = atomicParent(key);
            if (atomic != null && config.isSet(atomic)) existing.add(atomic);
        }
        for (String key : defaults.getKeys(true)) {
            if (defaults.isConfigurationSection(key) || config.isSet(key)) continue;
            String atomic = atomicParent(key);
            if (atomic != null && existing.contains(atomic)) continue; // 사용자가 정한 재료표 안에는 섞어 넣지 않음
            config.set(key, defaults.get(key));
            added.add(key);
        }
        if (added.isEmpty() && !migrated) return;
        saveConfig();
        if (!added.isEmpty()) getLogger().info("config.yml 에 새 설정 " + added.size() + "개를 기본값으로 추가했습니다: " + String.join(", ", added));
    }

    /** key 가 재료표/도전과제 조건 안에 있으면 그 표의 경로 (예: health-upgrade.steps) */
    private static String atomicParent(String key) {
        String[] parts = key.split("\\.");
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) path.append('.');
            path.append(parts[i]);
            if (parts[i].equals("steps") || parts[i].equals("advancements")) return path.toString();
        }
        return null;
    }

    /** 체력 재료표가 예전 기본값 그대로이면(직접 고친 적이 없으면) 새 탐험형 재료표로 바꿈 */
    private boolean migrateOldHealthSteps(org.bukkit.configuration.file.FileConfiguration config) {
        String p = "health-upgrade.steps.";
        boolean old = config.getInt(p + "8.APPLE") == 16 && config.getInt(p + "9.STONE") == 64
                && config.getInt(p + "10.IRON_INGOT") == 32 && config.getInt(p + "10.WHEAT") == 64
                && config.getInt(p + "20.NETHER_WART") == 192 && config.getInt(p + "20.GOLDEN_CARROT") == 640
                && config.getInt(p + "22.DIAMOND_BLOCK") == 192 && config.getInt(p + "22.SPONGE") == 16
                && config.isSet(p + "10.IRON_INGOT");
        boolean moved = false;
        // 이전 탐험형 재료표 (원목이 10 → 11 에 있던 것): 원목을 14 → 15 로 옮기고 10 → 11 은 포플러 원목 + 야영지 지도
        if (!old && config.getInt(p + "10.#border_logs") > 0 && config.getInt(p + "10.ABANDONED_CAMP_MAP") == 1
                && config.getInt(p + "14.BREEZE_ROD") == 8 && !config.isSet(p + "14.#border_logs")) {
            config.set(p + "10.#border_logs", null);
            config.set(p + "10.POPLAR_LOG", 32);
            config.set(p + "14.#border_logs", 1);
            getLogger().info("체력 강화: \"월드보더 내에서 얻을 수 있는 모든 원목\"을 10 → 11 에서 14 → 15 로 옮겼습니다");
            moved = true;
        }
        // 보더 안에 없을 수 있는 재료를 조건부로 (이전 탐험형 재료표 그대로일 때만)
        boolean changed = moved;
        String[][] conditional = {{"10", "POPLAR_LOG", "32", "poplar_log"}, {"11", "SULFUR", "16", "sulfur"},
                {"11", "SULFUR_CUBE_BUCKET", "1", "sulfur"}, {"14", "RESIN_CLUMP", "16", "pale_oak_log"}};
        if (!old && config.getInt(p + "14.BREEZE_ROD") == 8 && config.getInt(p + "14.#border_logs") > 0) {
            for (String[] c : conditional) {
                String plain = p + c[0] + "." + c[1];
                if (config.getInt(plain) != Integer.parseInt(c[2])) continue;
                config.set(plain, null);
                config.set(p + c[0] + "." + c[1] + "?" + c[3], Integer.parseInt(c[2]));
                changed = true;
            }
            if (changed) getLogger().info("체력 강화: 포플러 원목·유황·수지 덩어리를 \"월드보더 안에 있을 때만\" 요구하도록 바꿨습니다");
            return changed;
        }
        if (!old) return false;
        config.set("health-upgrade.steps", null); // 아래에서 새 기본 재료표가 통째로 들어감
        getLogger().info("체력 강화 재료표가 예전 기본값이라 새 탐험형 재료표로 바꿨습니다 (직접 고친 재료표는 바꾸지 않음)");
        return true;
    }
}
