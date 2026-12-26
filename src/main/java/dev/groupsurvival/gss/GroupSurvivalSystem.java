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
import dev.groupsurvival.gss.feature.JoinNoticeFeature;
import dev.groupsurvival.gss.feature.OfflineBodyFeature;
import dev.groupsurvival.gss.feature.PlayerHeadFeature;
import dev.groupsurvival.gss.feature.RandomSpawnFeature;
import dev.groupsurvival.gss.feature.SafeZoneFeature;
import dev.groupsurvival.gss.feature.ScheduleFeature;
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
    private dev.groupsurvival.gss.feature.DiscordWhitelistFeature discord;
    private dev.groupsurvival.gss.feature.BottleCampfireFeature bottleCampfire;
    private dev.groupsurvival.gss.feature.MonitorFeature monitor;
    private dev.groupsurvival.gss.feature.BackupFeature backup;
    private dev.groupsurvival.gss.feature.RestartFeature restart;
    private dev.groupsurvival.gss.feature.FeedbackFeature feedback;
    private dev.groupsurvival.gss.stats.PlayerStatsFeature stats;
    private dev.groupsurvival.gss.upgrade.LootSources lootSources;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        addMissingConfig();
        fileLog = new FileLog(getDataFolder().toPath(), getLogger());
        apolloPresent = Bukkit.getPluginManager().isPluginEnabled("Apollo-Bukkit");

        monitor = new dev.groupsurvival.gss.feature.MonitorFeature(this); // 휴대폰 감시 앱용 (플레이어 정보 없음)
        monitor.start();

        backup = new dev.groupsurvival.gss.feature.BackupFeature(this, fileLog); // 매일 자동 백업 (backup.*)
        backup.start();
        restart = new dev.groupsurvival.gss.feature.RestartFeature(this, fileLog); // gss restart now / wait, 매일 06:00 고정 재시작
        restart.start();
        feedback = new dev.groupsurvival.gss.feature.FeedbackFeature(this, fileLog); // 디스코드 DM 익명 피드백 (feedback.*)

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
        // 소진 재료 자동 감지 (출처 상자가 다 열렸는지). 원목 기록과 같은 청크 검사를 씀
        lootSources = new dev.groupsurvival.gss.upgrade.LootSources(this);
        if (borderLogs != null && getConfig().getBoolean("exhaustion.auto.enabled", true)) {
            register(lootSources);
            lootSources.start();
        }
        for (String command : new String[]{"강화", "체력강화", "성급함강화", "포화강화", "성급함"}) {
            Objects.requireNonNull(getCommand(command)).setExecutor(upgrades);
        }

        ElytraFeature elytra = new ElytraFeature(this, fileLog);
        register(elytra);

        ScheduleFeature schedule = new ScheduleFeature(this, fileLog, elytra);
        register(schedule);
        dev.groupsurvival.gss.upgrade.Exhaustion.setReporter(message -> {
            getLogger().info(message);
            fileLog.write("시스템/소진.log", dev.groupsurvival.gss.util.FileLog.line(message));
        });
        WorldBorderFeature border = null;
        if (getConfig().getBoolean("world-border.enabled", true)) {
            border = new WorldBorderFeature(this, fileLog, schedule);
            {
                border.setOnExpand((from, to) -> {
                    if (borderLogs != null) borderLogs.extendRange(to);
                    // 원목·유황 조건은 judgeHalf 로 바로 넓어진 보더 기준. 소진 재료는 새 지역에서 출처 구조물이 발견됐는지 확인
                    getServer().getScheduler().runTaskLater(this, () -> {
                        dev.groupsurvival.gss.upgrade.Exhaustion.recheck("월드보더 확장");
                        for (String line : dev.groupsurvival.gss.upgrade.Exhaustion.pendingReport()) {
                            getLogger().info(line);
                            fileLog.write("시스템/소진.log", dev.groupsurvival.gss.util.FileLog.line(line));
                        }
                    }, 20L);
                });
            }
            // day: 로 일차에 연결한 단계는 일차 알림에 같이 들어감 → 그 밖의 확장(gss border expand, at 으로 정한 단계)만 따로
            border.setOnStageChange((stage, text) -> {
                if (stage.byDay()) return;
                getServer().getScheduler().runTask(this, () -> {
                    if (discord != null) discord.borderChanged(stage.number(), text);
                });
            });
            border.start();
            WorldBorderFeature currentBorder = border;
            BorderLogFeature.setCurrentSize(() -> {
                WorldBorderFeature.Stage stage = currentBorder.targetStage();
                return stage == null ? 0 : stage.size();
            });
        }
        WorldBorderFeature borderForDays = border;
        schedule.setOnDayStart((n, changes) -> {
            List<String> all = new java.util.ArrayList<>();
            if (borderForDays != null) {
                String grow = borderForDays.dayChange(schedule.dayStart(n), n > 1 ? schedule.dayStart(n - 1) : null);
                if (grow != null) all.add(grow);
            }
            all.addAll(changes);
            // 서버가 켜지는 중이면 디스코드가 아직 없으므로 다음 틱에
            getServer().getScheduler().runTask(this, () -> {
                if (discord != null) discord.dayStarted(n, all);
            });
        });
        schedule.start();
        ServerStateFeature serverState = new ServerStateFeature(this, border, schedule);
        discord = new dev.groupsurvival.gss.feature.DiscordWhitelistFeature(this, fileLog);
        discord.start(); // discord.enabled 가 꺼져 있으면 시작하지 않음 (gss discord reload 로 나중에 켤 수 있음)
        JoinNoticeFeature joinNotice = null;
        if (getConfig().getBoolean("join-notice.enabled", true)) {
            joinNotice = new JoinNoticeFeature(this, schedule);
            register(joinNotice);
        }
        register(serverState);
        GssCommand gssCommand = new GssCommand(elytra, upgrades, border, serverState, borderLogs, joinNotice, discord, restart);
        Objects.requireNonNull(getCommand("gss")).setExecutor(gssCommand);

        register(new DragonFeature(this));
        register(new dev.groupsurvival.gss.feature.SleepFeature(this));
        if (getConfig().getBoolean("hidden.bottle-campfire.enabled", true)) {
            bottleCampfire = new dev.groupsurvival.gss.feature.BottleCampfireFeature(this);
            bottleCampfire.start();
        }
        if (getConfig().getBoolean("vault.enabled", true)) register(new dev.groupsurvival.gss.feature.VaultCooldownFeature(this));
        if (getConfig().getBoolean("silverfish.remove", true)) {
            SilverfishFeature silverfish = new SilverfishFeature(this);
            register(silverfish);
            silverfish.start();
        }
        register(new CommunicationFeature(this));
        if (getConfig().getBoolean("closing.spectator-on-join", true)) register(new dev.groupsurvival.gss.feature.ClosingFeature(this));
        var spawnHistory = new dev.groupsurvival.gss.feature.SpawnHistoryFeature(this, fileLog);
        gssCommand.setSpawnHistory(spawnHistory);
        for (String name : new String[]{"스폰기록", "스폰이동"}) {
            Objects.requireNonNull(getCommand(name)).setExecutor(spawnHistory);
            Objects.requireNonNull(getCommand(name)).setTabCompleter(spawnHistory);
        }
        var summonAll = new dev.groupsurvival.gss.feature.SummonAllFeature(fileLog);
        Objects.requireNonNull(getCommand("모두소환")).setExecutor(summonAll);
        Objects.requireNonNull(getCommand("모두소환")).setTabCompleter(summonAll);
        register(new HandSwapActionFeature(this, fileLog));
        register(new ActivityLogFeature(fileLog));
        if (getConfig().getBoolean("random-spawn.enabled", true)) register(new RandomSpawnFeature(this));
        if (getConfig().getBoolean("auth.enabled", true)) {
            AuthFeature auth = new AuthFeature(this, fileLog);
            register(auth);
            Objects.requireNonNull(getCommand("인증")).setExecutor(auth);
            if (joinNotice != null) joinNotice.setSkipTitle(auth::isPending);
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
        if (getConfig().getBoolean("stats.enabled", true)) {
            // 플레이어별 통계 (관리자 전용 파일: logs/플레이어/<닉네임>/)
            stats = new dev.groupsurvival.gss.stats.PlayerStatsFeature(this, fileLog, schedule::currentDay, safeZone::isInZone);
            register(stats);
            stats.start();
            Objects.requireNonNull(getCommand("통계")).setExecutor(stats);
        } else {
            Objects.requireNonNull(getCommand("통계")).setExecutor((sender, command, label, args) -> {
                sender.sendMessage("통계 기능이 꺼져 있습니다.");
                return true;
            });
        }
        if (getConfig().getBoolean("offline-body.enabled", true)) {
            offlineBodies = new OfflineBodyFeature(this, fileLog, safeZone::isInZone, heads);
            register(offlineBodies);
            if (upgrades != null) upgrades.linkCombat(offlineBodies);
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

        noPlayerNameCompletion();
        getLogger().info("Group Survival System 활성화 완료");
        // 서버가 다 켜진 뒤(첫 틱) 디스코드에 켜짐 알림. 지난번에 터졌으면 "다시 켜짐"
        String previous = monitor.previousShutdown();
        String restartedBy = restart.restartedBy(); // gss restart 로 다시 켜졌으면 "재시작 완료" (한 번만)
        Bukkit.getScheduler().runTask(this, () -> discord.serverStarted(previous, restartedBy));
    }

    /**
     * 탭 자동완성이 없는 명령어는 Bukkit 이 "보이는 플레이어의 진짜 닉네임"을 제안함 (/nv 다음에 근처 사람 닉네임이 뜸).
     * 이 플러그인의 플레이어 명령어는 인자로 플레이어 이름을 받지 않으므로 아무것도 제안하지 않게 함.
     */
    private void noPlayerNameCompletion() {
        for (String name : java.util.List.of("인증", "nv", "성급함", "강화", "체력강화", "성급함강화", "포화강화", "통계")) {
            org.bukkit.command.PluginCommand command = getCommand(name);
            if (command != null) command.setTabCompleter((sender, cmd, label, args) -> java.util.List.of());
        }
    }

    @Override
    public void onDisable() {
        if (upgrades != null) upgrades.closeAll();
        if (offlineBodies != null) offlineBodies.shutdown();
        if (borderLogs != null) borderLogs.save();
        if (lootSources != null) lootSources.shutdown();
        if (discord != null) {
            discord.serverStopping(restart != null && restart.restarting()); // 서버 꺼짐(재시작) 알림 (status-channel-id)
            discord.shutdown();
        }
        if (bottleCampfire != null) bottleCampfire.stop();
        if (monitor != null) monitor.shutdown();
        if (backup != null) backup.shutdown();
        if (restart != null) restart.shutdown();
        if (stats != null) stats.shutdown();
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
        migrated |= migrateDaySchedule(config);
        migrated |= migrateOldHasteSteps(config);
        migrated |= migrateTrimTemplates(config);
        // 디스코드 오픈 안내: 예전 기본값 1시간 전 → 3시간 전
        if (config.isSet("discord.start-message-minutes-before") && config.getLong("discord.start-message-minutes-before") == 60) {
            config.set("discord.start-message-minutes-before", 180);
            getLogger().info("디스코드 오픈 안내를 1시간 전 → 3시간 전으로 바꿨습니다 (discord.start-message-minutes-before)");
            migrated = true;
        }
        // 경험치 배율 이벤트: 처음 생길 때(업데이트 후 첫 시작) 그 시각부터 시작
        if (!config.isSet("xp-boost.from")) {
            String now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Seoul"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            config.set("xp-boost.from", now);
            getLogger().info("경험치 배율 이벤트를 지금(" + now + ")부터 시작합니다 (xp-boost)");
            migrated = true;
        }
        // 플레이어가 보이는 거리: 예전 기본값 48·96 → 196 (직접 바꾼 값이면 건드리지 않음)
        double oldRange = config.getDouble("anonymity.visibility-range");
        if (config.isSet("anonymity.visibility-range") && (oldRange == 48 || oldRange == 96)) {
            config.set("anonymity.visibility-range", 196);
            getLogger().info("플레이어가 보이는 거리를 " + (int) oldRange + " → 196블록으로 바꿨습니다 (anonymity.visibility-range)");
            migrated = true;
        }
        // 밤 넘기기: 예전 기본값 70% → 50% (직접 바꾼 값이면 건드리지 않음)
        if (config.isSet("sleep.players-percentage") && config.getInt("sleep.players-percentage") == 70) {
            config.set("sleep.players-percentage", 50);
            getLogger().info("밤 넘기기 비율을 70% → 50%로 바꿨습니다 (sleep.players-percentage)");
            migrated = true;
        }
        // Lunar 모드 제한: 예전 기본 목록 그대로면 높이 제한(HeightLimit) 표시도 끔 (목록을 직접 고쳤으면 건드리지 않음)
        java.util.List<String> lunarOld = java.util.List.of("Minimap.ENABLED", "Coordinates.ENABLED", "Waypoints.ENABLED",
                "LocatorBar.ENABLED", "TeamView.ENABLED", "Markers.ENABLED", "MumbleLink.ENABLED", "Waila.SHOW_BLOCK_COORDS",
                "DirectionHud.SHOW_TEAMMATES", "DirectionHud.SHOW_WAYPOINTS", "DirectionHud.SHOW_EXTERNAL_MARKERS");
        if (config.isSet("lunar.disabled-options") && config.getStringList("lunar.disabled-options").equals(lunarOld)) {
            java.util.List<String> list = new java.util.ArrayList<>(lunarOld);
            list.add("HeightLimit.ENABLED");
            config.set("lunar.disabled-options", list);
            getLogger().info("Lunar 높이 제한(HeightLimit) 표시도 끄도록 lunar.disabled-options 에 추가했습니다");
            migrated = true;
        }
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
            if (parts[i].equals("steps") || parts[i].equals("advancements") || parts[i].equals("alternatives")) return path.toString();
        }
        return null;
    }

    /**
     * 체력 재료표가 이 플러그인의 예전 기본값 그대로이면(직접 고친 적이 없으면) 새 기본 재료표로 통째로 바꿈.
     * 예전 기본값: 처음 재료표(다이아 블록 등), 이전 탐험형 재료표들(바다의 심장이 16 → 17 에 있던 것).
     * 직접 고친 재료표는 바꾸지 않음.
     */
    private boolean migrateOldHealthSteps(org.bukkit.configuration.file.FileConfiguration config) {
        String p = "health-upgrade.steps.";
        boolean original = config.getInt(p + "8.APPLE") == 16 && config.getInt(p + "10.IRON_INGOT") == 32
                && config.getInt(p + "20.NETHER_WART") == 192 && config.getInt(p + "22.DIAMOND_BLOCK") == 192;
        boolean exploration = config.getInt(p + "8.APPLE") == 16 && config.getInt(p + "13.BLAZE_ROD") == 8
                && config.getInt(p + "16.HEART_OF_THE_SEA") == 1 && config.getInt(p + "17.NETHERITE_INGOT") == 1
                && config.getInt(p + "22.MUSIC_DISC_RELIC") == 1;
        // 바로 이전 재료표들 (대체 재료가 없던 것, 수지 덩어리가 있던 것)
        boolean beforeAlternatives = config.getInt(p + "15.HEART_OF_THE_SEA") == 1 && config.getInt(p + "21.PIGLIN_HEAD") == 1
                && (config.getInt(p + "22.MUSIC_DISC_BOUNCE") == 1 || config.getInt(p + "18.RESIN_CLUMP?pale_oak_log") == 16);
        boolean tweaked = false;
        // 바로 이전 기본 재료표 (15 → 16 에 거북 인갑이 없던 것): 인갑만 추가
        if (!original && !exploration && !beforeAlternatives && config.getInt(p + "15.HEART_OF_THE_SEA") == 1
                && config.getInt(p + "15.NAUTILUS_SHELL") == 4 && config.isSet(p + "12.DRIPSTONE_BLOCK?!sulfur&dripstone_block")
                && !config.isSet(p + "15.TURTLE_SCUTE")) {
            config.set(p + "15.TURTLE_SCUTE", 1);
            getLogger().info("체력 강화: 15 → 16 에 거북 인갑 1개를 추가했습니다");
            tweaked = true;
        }
        // 무거운 코어를 20 → 21 에서 21 → 22 로 (이전 기본 재료표 그대로일 때)
        if (!original && !exploration && !beforeAlternatives && config.getInt(p + "20.HEAVY_CORE") == 1
                && config.getInt(p + "21.PIGLIN_HEAD") == 1 && !config.isSet(p + "21.HEAVY_CORE")) {
            config.set(p + "20.HEAVY_CORE", null);
            config.set(p + "21.HEAVY_CORE", 1);
            getLogger().info("체력 강화: 무거운 코어를 20 → 21 에서 21 → 22 로 옮겼습니다");
            tweaked = true;
        }
        if (tweaked) return true;
        if (!original && !exploration && !beforeAlternatives) return false;
        config.set("health-upgrade.steps", null); // 아래에서 새 기본 재료표가 통째로 들어감
        getLogger().info("체력 강화 재료표가 예전 기본값이라 새 재료표로 바꿨습니다 (직접 고친 재료표는 바꾸지 않음)");
        return true;
    }

    /**
     * 벡스·침묵 갑옷 장식 형판(맵에서 다 떨어지는 재료)을 재생되는 재료로 바꿈:
     * 18 → 19 벡스 형판 → 불길한 병 3, 22 → 23 침묵 형판 → 네더의 별 1. 대체 재료·소진 감지 설정에서도 뺌
     */
    private boolean migrateTrimTemplates(org.bukkit.configuration.file.FileConfiguration config) {
        boolean changed = false;
        String vex = "VEX_ARMOR_TRIM_SMITHING_TEMPLATE", silence = "SILENCE_ARMOR_TRIM_SMITHING_TEMPLATE";
        String p = "health-upgrade.steps.";
        if (config.isSet(p + "18." + vex)) {
            config.set(p + "18." + vex, null);
            if (!config.isSet(p + "18.OMINOUS_BOTTLE")) config.set(p + "18.OMINOUS_BOTTLE", 3);
            getLogger().info("체력 강화 18 → 19: 벡스 갑옷 장식 형판 → 불길한 병 3개로 바꿨습니다 (재생되는 재료)");
            changed = true;
        }
        if (config.isSet(p + "22." + silence)) {
            config.set(p + "22." + silence, null);
            if (!config.isSet(p + "22.NETHER_STAR")) config.set(p + "22.NETHER_STAR", 1);
            getLogger().info("체력 강화 22 → 23: 침묵 갑옷 장식 형판 → 네더의 별 1개로 바꿨습니다 (재생되는 재료)");
            changed = true;
        }
        for (String path : new String[]{"health-upgrade.alternatives.", "exhaustion.sources.", "exhaustion.auto.loot-tables."}) {
            for (String item : new String[]{vex, silence}) {
                if (config.isSet(path + item)) {
                    config.set(path + item, null);
                    changed = true;
                }
            }
        }
        java.util.List<String> items = new java.util.ArrayList<>(config.getStringList("exhaustion.items"));
        if (items.removeIf(i -> i.equalsIgnoreCase(vex) || i.equalsIgnoreCase(silence))) {
            config.set("exhaustion.items", items);
            changed = true;
        }
        return changed;
    }

    /** 성급함 재료표가 예전 기본값(다이아 64개, 회복 나침반·드래곤 머리) 그대로이면 새 기본 재료표로 바꿈 */
    private boolean migrateOldHasteSteps(org.bukkit.configuration.file.FileConfiguration config) {
        String p = "haste-upgrade.steps.";
        if (config.getInt(p + "0.DIAMOND") != 64 || config.getInt(p + "1.RECOVERY_COMPASS") != 1
                || config.getInt(p + "1.DRAGON_HEAD") != 1) return false;
        config.set("haste-upgrade.steps", null); // 아래에서 새 기본 재료표가 통째로 들어감
        getLogger().info("성급함 강화 재료표가 예전 기본값이라 새 재료표로 바꿨습니다 (직접 고친 재료표는 바꾸지 않음)");
        return true;
    }

    /** 월드보더 단계·MOTD 가 예전 기본값(날짜 직접 지정)이면 일차 일정 방식으로 바꿈 */
    private boolean migrateDaySchedule(org.bukkit.configuration.file.FileConfiguration config) {
        boolean changed = false;
        java.util.List<java.util.Map<?, ?>> stages = config.getMapList("world-border.stages");
        if (stages.size() == 3 && "2026-12-31 16:30".equals(String.valueOf(stages.get(1).get("at")))
                && "2027-01-31 16:30".equals(String.valueOf(stages.get(2).get("at")))) {
            config.set("world-border.stages", null); // 새 기본값(일차 연결)이 들어감
            changed = true;
        }
        if ("&a%stage%단계 &7· &f%size% &7· 다음 단계까지 &f%countdown%".equals(config.getString("motd.running"))) {
            config.set("motd.running", null);
            changed = true;
        }
        if ("&a%stage%단계 &7· &f%size%".equals(config.getString("motd.running-final"))) {
            config.set("motd.running-final", null);
            changed = true;
        }
        if (changed) getLogger().info("월드보더 단계·MOTD 를 일차 일정(1일차·2일차·3일차) 방식으로 바꿨습니다");
        // 서버 시작 일정: 2026-12-06(일) 14:00, 2일차 월요일 자정, 3일차 화요일 자정 (비어 있을 때만 채움)
        String openAt = config.getString("server-state.open-at", "");
        if (openAt == null || openAt.isBlank()) {
            config.set("server-state.open-at", "2026-12-06 14:00");
            getLogger().info("서버 시작 시각을 2026-12-06 14:00 으로 정했습니다 (server-state.open-at)");
            changed = true;
        }
        java.util.List<java.util.Map<?, ?>> dayList = config.getMapList("schedule.days");
        boolean missingAt = dayList.size() >= 3 && dayList.get(1).get("at") == null && dayList.get(2).get("at") == null
                && Integer.valueOf(2).equals(dayList.get(1).get("day")) && Integer.valueOf(3).equals(dayList.get(2).get("day"));
        if (missingAt) {
            java.util.List<java.util.Map<String, Object>> updated = new java.util.ArrayList<>();
            for (java.util.Map<?, ?> day : dayList) {
                java.util.Map<String, Object> copy = new java.util.LinkedHashMap<>();
                day.forEach((k, v) -> copy.put(String.valueOf(k), v));
                updated.add(copy);
            }
            updated.get(1).put("at", "2026-12-07 00:00");
            updated.get(2).put("at", "2026-12-08 00:00");
            config.set("schedule.days", updated);
            getLogger().info("일차 일정: 2일차 2026-12-07 00:00, 3일차 2026-12-08 00:00 으로 정했습니다");
            changed = true;
        }
        // 접속 공지 Gist 주소가 비어 있으면 기본 Gist 로
        String gist = config.getString("join-notice.gist-url", "");
        if (config.isSet("join-notice.gist-url") && (gist == null || gist.isBlank())) {
            config.set("join-notice.gist-url", "https://gist.github.com/ybaf100/36effef43699a5f855b787eb85239e6a");
            getLogger().info("접속 공지 Gist 주소를 기본값으로 정했습니다 (join-notice.gist-url)");
            changed = true;
        }
        // 예전 기본값 (1일차 경험치 2배) → 1배 (기본값은 배율 변화 없음)
        java.util.List<java.util.Map<?, ?>> days = config.getMapList("schedule.days");
        if (days.size() == 3 && days.get(0).get("xp-multiplier") instanceof Number first && first.doubleValue() == 2.0
                && days.get(2).get("xp-multiplier") instanceof Number third && third.doubleValue() == 1.0
                && Boolean.TRUE.equals(days.get(2).get("elytra"))) {
            java.util.List<java.util.Map<String, Object>> updated = new java.util.ArrayList<>();
            for (java.util.Map<?, ?> day : days) {
                java.util.Map<String, Object> copy = new java.util.LinkedHashMap<>();
                day.forEach((k, v) -> copy.put(String.valueOf(k), v));
                updated.add(copy);
            }
            updated.get(0).put("xp-multiplier", 1.0);
            config.set("schedule.days", updated);
            getLogger().info("일차 일정: 1일차 경험치 배율을 예전 기본값 2배에서 1배로 바꿨습니다 (기본값은 배율 변화 없음)");
            changed = true;
        }
        return changed;
    }
}
