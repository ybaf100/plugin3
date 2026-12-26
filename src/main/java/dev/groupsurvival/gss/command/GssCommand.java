package dev.groupsurvival.gss.command;

import dev.groupsurvival.gss.feature.ElytraFeature;
import dev.groupsurvival.gss.feature.ServerStateFeature;
import dev.groupsurvival.gss.feature.WorldBorderFeature;
import dev.groupsurvival.gss.upgrade.UpgradeFeature;
import dev.groupsurvival.gss.upgrade.UpgradeTrack;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/**
 * 콘솔 전용 관리 명령어.
 *   gss elytra <on|off|status>
 *   gss health <플레이어> [하트]      (하트를 빼면 현재 값 확인)
 *   gss haste <플레이어> [0|1|2]
 *   gss border                       (월드보더 단계 확인)
 *   gss maintenance <on [이유]|off>   (점검 모드)
 *   gss state                        (서버 상태 확인)
 */
public final class GssCommand implements CommandExecutor {

    private final ElytraFeature elytra;
    private final UpgradeFeature upgrades;
    private final WorldBorderFeature border;
    private final ServerStateFeature state;

    private final dev.groupsurvival.gss.feature.BorderLogFeature borderLogs;
    private final dev.groupsurvival.gss.feature.JoinNoticeFeature joinNotice;
    private final dev.groupsurvival.gss.feature.DiscordWhitelistFeature discord;
    private final dev.groupsurvival.gss.feature.RestartFeature restart;
    private dev.groupsurvival.gss.feature.SpawnHistoryFeature spawnHistory;

    public void setSpawnHistory(dev.groupsurvival.gss.feature.SpawnHistoryFeature spawnHistory) {
        this.spawnHistory = spawnHistory;
    }

    public GssCommand(ElytraFeature elytra, UpgradeFeature upgrades, WorldBorderFeature border, ServerStateFeature state,
                      dev.groupsurvival.gss.feature.BorderLogFeature borderLogs,
                      dev.groupsurvival.gss.feature.JoinNoticeFeature joinNotice,
                      dev.groupsurvival.gss.feature.DiscordWhitelistFeature discord,
                      dev.groupsurvival.gss.feature.RestartFeature restart) {
        this.discord = discord;
        this.restart = restart;
        this.borderLogs = borderLogs;
        this.joinNotice = joinNotice;
        this.elytra = elytra;
        this.upgrades = upgrades;
        this.border = border;
        this.state = state;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof ConsoleCommandSender) && !(sender instanceof RemoteConsoleCommandSender)) {
            sender.sendMessage("이 명령어는 콘솔에서만 사용할 수 있습니다.");
            return true;
        }
        String sub = args.length >= 1 ? args[0].toLowerCase() : "";
        switch (sub) {
            case "elytra" -> elytra(sender, args);
            case "health" -> upgrade(sender, args, upgrades.healthTrack());
            case "haste" -> upgrade(sender, args, upgrades.hasteTrack());
            case "saturation" -> upgrade(sender, args, upgrades.saturationTrack());
            case "maintenance" -> maintenance(sender, args);
            case "state" -> state.status().forEach(sender::sendMessage);
            case "exhausted" -> exhausted(sender, args);
            case "stats" -> {
                var stats = dev.groupsurvival.gss.stats.PlayerStatsFeature.current();
                if (stats == null) sender.sendMessage("[GSS] 플레이어 통계 기능이 꺼져 있습니다 (stats.enabled).");
                else stats.command(args, sender::sendMessage);
            }
            case "backup" -> {
                var backup = dev.groupsurvival.gss.feature.BackupFeature.current();
                if (backup == null) sender.sendMessage("[GSS] 백업 기능을 쓸 수 없습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("now")) {
                    int countdown = backup.countdownSeconds();
                    if (args.length >= 3) {
                        try {
                            countdown = Math.max(0, Integer.parseInt(args[2]));
                        } catch (NumberFormatException e) {
                            sender.sendMessage("[GSS] 초는 숫자로: gss backup now [초]");
                            return true;
                        }
                    }
                    backup.run("manual", countdown, sender::sendMessage);
                }
                else backup.status().forEach(sender::sendMessage);
            }
            case "silverfish" -> {
                var silverfish = dev.groupsurvival.gss.feature.SilverfishFeature.current();
                if (silverfish == null) sender.sendMessage("[GSS] 좀벌레 제거 기능이 꺼져 있습니다 (silverfish.remove).");
                else silverfish.checker().command(args, sender::sendMessage);
            }
            case "spawns" -> {
                if (spawnHistory == null) sender.sendMessage("[GSS] 스폰 기록 기능을 쓸 수 없습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("export")) spawnHistory.exportBlueMap(sender::sendMessage);
                else spawnHistory.listFirstSpawns(sender::sendMessage);
            }
            case "restart" -> {
                if (restart == null) sender.sendMessage("[GSS] 재시작 기능을 쓸 수 없습니다.");
                else restart.command(args, sender::sendMessage);
            }
            case "feedback" -> {
                var feedback = dev.groupsurvival.gss.feature.FeedbackFeature.current();
                if (feedback == null) sender.sendMessage("[GSS] 피드백 기능을 쓸 수 없습니다.");
                else feedback.command(args, sender::sendMessage);
            }
            case "monitor" -> {
                var monitor = dev.groupsurvival.gss.feature.MonitorFeature.current();
                if (monitor == null) sender.sendMessage("[GSS] 모니터가 꺼져 있습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("newtoken")) monitor.newToken(sender::sendMessage);
                else monitor.status().forEach(sender::sendMessage);
            }
            case "discord" -> {
                if (discord == null) sender.sendMessage("[GSS] 디스코드 봇이 꺼져 있습니다 (discord.enabled).");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("reload")) discord.reload(sender::sendMessage);
                else if (args.length >= 2 && args[1].equalsIgnoreCase("test"))
                    discord.test(String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)), sender::sendMessage);
                else if (args.length >= 3 && args[1].equalsIgnoreCase("unlink")) discord.unlink(args[2], sender::sendMessage);
                else discord.status().forEach(sender::sendMessage);
            }
            case "notice" -> {
                if (joinNotice == null) sender.sendMessage("[GSS] 접속 공지 기능이 꺼져 있습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("reload")) joinNotice.fetch(sender::sendMessage);
                else joinNotice.status().forEach(sender::sendMessage);
            }
            case "logs" -> {
                if (borderLogs == null) sender.sendMessage("[GSS] 원목 기록 기능이 꺼져 있습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("scan")) borderLogs.scanExisting(sender::sendMessage);
                else borderLogs.status().forEach(sender::sendMessage);
            }
            case "border" -> {
                if (border == null) sender.sendMessage("[GSS] 월드보더 기능이 꺼져 있습니다.");
                else if (args.length >= 2 && args[1].equalsIgnoreCase("expand")) {
                    if (args.length < 3) {
                        sender.sendMessage("사용법: gss border expand <크기> [분]  (예: gss border expand 12500 10 → 12500×12500 으로 10분에 걸쳐)");
                        return true;
                    }
                    try {
                        double size = Double.parseDouble(args[2]);
                        Double minutes = args.length >= 4 ? Double.parseDouble(args[3]) : null;
                        border.expand(size, minutes, sender::sendMessage);
                        sender.sendMessage("[GSS] 원목·유황 등 \"보더 안에 있는지\" 조건은 넓어진 보더 기준으로 바로 다시 판단됩니다 (이미 그 단계를 깬 사람은 상관없음).");
                        sender.sendMessage("[GSS] 새 지역은 Chunky 로 미리 생성하세요 (예: chunky radius " + Math.round(size / 2) + " → chunky start). 생성되면 원목·구조물이 기록되고 소진 재료가 자동으로 다시 확인됩니다.");
                    } catch (NumberFormatException e) {
                        sender.sendMessage("[GSS] 숫자를 입력하세요: gss border expand <크기> [분]");
                    }
                } else border.status().forEach(sender::sendMessage);
            }
            default -> {
                sender.sendMessage("사용법: gss elytra <on|off|status>");
                sender.sendMessage("        gss health <플레이어> [하트]");
                sender.sendMessage("        gss haste <플레이어> [0|1|2]");
                sender.sendMessage("        gss saturation <플레이어> [0|1]");
                sender.sendMessage("        gss border [expand <크기> [분]]  (월드보더 단계 확인 / 정해진 단계보다 더 넓히기)");
                sender.sendMessage("        gss maintenance <on [이유]|off>  (점검 모드)");
                sender.sendMessage("        gss state  (서버 상태 확인)");
                sender.sendMessage("        gss discord [reload|test [문구]|unlink <닉네임|디스코드ID>]  (디스코드 봇 상태 / 설정 다시 읽기 / 테스트 메시지 / 연결 해제)");
                sender.sendMessage("        gss stats <닉네임|결산>  (플레이어 통계 요약 / 전체 순위 → logs/플레이어/)");
                sender.sendMessage("        gss backup [now [초]]  (자동 백업 상태 / 카운트다운 뒤 백업, 0 = 바로)");
                sender.sendMessage("        gss silverfish [all]  (좀벌레 더블체크: 불러온 청크·접속자 / all = 저장된 모든 청크, 남은 것은 바로 정리)");
                sender.sendMessage("        gss restart [now|wait|cancel]  (재시작 상태 / 바로 재시작 / 오전 2~7시에 접속자 0명 30초 유지되면 재시작 / 예약 취소)");
                sender.sendMessage("        gss feedback [개수|block <번호|닉네임|디스코드ID>|unblock <…>|delete <번호>|on|off]  (디스코드 DM 익명 피드백 보기 / 보낸 사람 차단 / 전체 끄기)");
                sender.sendMessage("        gss monitor [newtoken]  (휴대폰 감시 앱 주소·토큰 확인 / 토큰 새로 만들기)");
                sender.sendMessage("        gss notice [reload]  (접속 공지 보기 / Gist 에서 다시 받아오기)");
                sender.sendMessage("        gss exhausted <add|remove|list|recheck|status> [재료]  (맵에서 다 떨어진 강화 재료 → 대체 재료, status = 자동 감지 현황)");
                sender.sendMessage("        gss logs [scan]  (월드보더 안에서 발견된 원목 종류 / 이미 생성된 청크 검사)");
            }
        }
        return true;
    }

    private void exhausted(CommandSender sender, String[] args) {
        String sub = args.length >= 2 ? args[1].toLowerCase() : "list";
        java.util.Set<String> known = new java.util.TreeSet<>();
        for (UpgradeTrack track : java.util.List.of(upgrades.healthTrack(), upgrades.hasteTrack(), upgrades.saturationTrack())) {
            known.addAll(track.alternativeKeys());
        }
        switch (sub) {
            case "add", "remove" -> {
                if (args.length < 3) {
                    sender.sendMessage("사용법: gss exhausted " + sub + " <재료>  (대체 재료가 정해진 재료: " + String.join(", ", known) + ")");
                    return;
                }
                String key = dev.groupsurvival.gss.upgrade.Exhaustion.normalize(args[2]);
                if (sub.equals("add") && !known.contains(key)) {
                    sender.sendMessage("[GSS] " + key + " 는 대체 재료가 정해져 있지 않습니다. 대체 재료가 있는 재료: " + String.join(", ", known));
                    return;
                }
                boolean changed = sub.equals("add") ? dev.groupsurvival.gss.upgrade.Exhaustion.add(key) : dev.groupsurvival.gss.upgrade.Exhaustion.remove(key);
                sender.sendMessage("[GSS] " + key + (sub.equals("add") ? (changed ? " 소진 처리 → 이제 대체 재료가 필요합니다" : " 는 이미 소진 처리됨")
                        : (changed ? " 소진 해제 → 원래 재료로 돌아갑니다" : " 는 소진 처리되어 있지 않음")));
                if (changed) sender.sendMessage("  (그 재료를 이미 넣어 둔 플레이어의 넣은 양은 대체 재료로 옮겨지지 않습니다)");
            }
            case "recheck" -> {
                java.util.List<String> restored = dev.groupsurvival.gss.upgrade.Exhaustion.recheck("콘솔 gss exhausted recheck");
                if (restored.isEmpty()) sender.sendMessage("[GSS] 새로 복구된 소진 재료가 없습니다.");
                else restored.forEach(sender::sendMessage);
                dev.groupsurvival.gss.upgrade.Exhaustion.pendingReport().forEach(sender::sendMessage);
            }
            case "status" -> {
                var loot = dev.groupsurvival.gss.upgrade.LootSources.current();
                if (loot == null) sender.sendMessage("[GSS] 소진 자동 감지가 꺼져 있습니다 (exhaustion.auto.enabled, border-logs.enabled)");
                else loot.status().forEach(sender::sendMessage);
            }
            default -> {
                java.util.List<String> list = dev.groupsurvival.gss.upgrade.Exhaustion.list();
                sender.sendMessage("[GSS] 소진 처리된 재료: " + (list.isEmpty() ? "없음" : String.join(", ", list)));
                sender.sendMessage("  대체 재료가 정해진 재료: " + String.join(", ", known));
            }
        }
    }

    private void maintenance(CommandSender sender, String[] args) {
        String sub = args.length >= 2 ? args[1].toLowerCase() : "";
        switch (sub) {
            case "on" -> {
                String reason = args.length >= 3 ? String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)) : null;
                state.setMaintenance(true, reason);
                sender.sendMessage("[GSS] 점검 모드 켜짐 (OP 외 접속 차단, 접속 중인 일반 플레이어는 내보냄)");
            }
            case "off" -> {
                state.setMaintenance(false, null);
                sender.sendMessage("[GSS] 점검 모드 꺼짐");
            }
            default -> sender.sendMessage("사용법: gss maintenance on [이유] | gss maintenance off");
        }
    }

    private void elytra(CommandSender sender, String[] args) {
        String sub = args.length >= 2 ? args[1].toLowerCase() : "status";
        switch (sub) {
            case "on" -> {
                elytra.setAllowed(true);
                sender.sendMessage("[GSS] 겉날개 허용: 액자에서 뗄 수 있고 활공 가능");
            }
            case "off" -> {
                elytra.setAllowed(false);
                sender.sendMessage("[GSS] 겉날개 금지: 액자에서 뗄 수 없고 활공 불가");
            }
            default -> sender.sendMessage("[GSS] 겉날개 상태: " + (elytra.isAllowed() ? "허용" : "금지"));
        }
    }

    private void upgrade(CommandSender sender, String[] args, UpgradeTrack track) {
        if (args.length < 2) {
            sender.sendMessage("사용법: gss " + track.id() + " <플레이어> [" + track.start() + "~" + track.max() + "]");
            return;
        }
        Player player = Bukkit.getPlayerExact(args[1]);
        if (player == null) {
            sender.sendMessage("[GSS] 접속 중인 플레이어만 바꿀 수 있습니다: " + args[1]);
            return;
        }
        if (args.length < 3) {
            sender.sendMessage("[GSS] " + player.getName() + " " + track.name() + ": " + track.label(upgrades.level(player, track)));
            return;
        }
        int value;
        try {
            value = Integer.parseInt(args[2]);
        } catch (NumberFormatException e) {
            sender.sendMessage("[GSS] 숫자를 입력하세요: " + args[2]);
            return;
        }
        if (value < track.start() || value > track.max()) {
            sender.sendMessage("[GSS] 범위: " + track.start() + "~" + track.max());
            return;
        }
        upgrades.setLevel(player, track, value);
        sender.sendMessage("[GSS] " + player.getName() + " " + track.name() + " → " + track.label(value)
                + " (지금 단계에 넣은 재료는 초기화됨)");
    }
}
