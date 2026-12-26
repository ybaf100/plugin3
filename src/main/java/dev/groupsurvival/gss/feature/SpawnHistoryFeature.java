package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

/**
 * 스폰 지점 기록 (누구나 쓸 수 있음. /스폰이동 은 OP 가 아니면 관전 모드에서만).
 *   /스폰기록 <닉네임> [최근]   맨 처음 스폰 지점(stats/<uuid>.yml) + logs/플레이어/<닉네임>/스폰.log 전체를 채팅으로
 *                              ("최근" 을 붙이면 최근 20줄만). 좌표마다 [이동] 버튼
 *   /스폰이동 <월드> <x> <z>    그 x, z 의 맨 꼭대기 블록 위로 순간이동 ([이동] 버튼이 부르는 명령)
 * 콘솔: gss spawns         모두의 맨 처음 스폰 지점 목록
 *       gss spawns export  BlueMap 지도 설정에 붙여 넣을 마커(marker-sets) 파일 → bluemap/첫스폰-markers.conf
 * 스폰.log 는 통계 기능(stats)이 남김: 첫 접속 위치, 침대·정박기로 바꾼 스폰 지점, 리스폰 위치.
 */
public final class SpawnHistoryFeature implements TabExecutor {

    private static final Pattern PLACE = Pattern.compile("(오버월드|네더|엔드) (-?\\d+), (-?\\d+), (-?\\d+)");
    private static final int DEFAULT_LINES = 20;

    private final JavaPlugin plugin;
    private final FileLog log;
    private final Path playerDir;
    private final Path statsDir;

    public SpawnHistoryFeature(JavaPlugin plugin, FileLog log) {
        this.plugin = plugin;
        this.log = log;
        this.playerDir = plugin.getDataFolder().toPath().resolve("logs").resolve("플레이어");
        this.statsDir = plugin.getDataFolder().toPath().resolve("stats");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (command.getName().equals("스폰이동")) return teleport(sender, args);
        if (args.length < 1) {
            sender.sendMessage(Component.text("사용법: /" + label + " <닉네임> [최근]", NamedTextColor.GRAY));
            return true;
        }
        Path file = findLog(args[0]);
        String[] first = firstSpawn(args[0]); // {닉네임, 처음 스폰 지점}
        if (file == null && first == null) {
            sender.sendMessage(Component.text("스폰 기록이 없습니다: " + args[0], NamedTextColor.RED));
            return true;
        }
        List<String> lines = new ArrayList<>();
        if (file != null) {
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                sender.sendMessage(Component.text("스폰 기록을 읽지 못했습니다: " + e.getMessage(), NamedTextColor.RED));
                return true;
            }
        }
        lines.removeIf(String::isBlank);
        boolean recent = args.length >= 2 && (args[1].equals("최근") || args[1].equalsIgnoreCase("recent"));
        int from = recent ? Math.max(0, lines.size() - DEFAULT_LINES) : 0;
        String name = file != null ? file.getParent().getFileName().toString() : first[0];
        sender.sendMessage(Component.text("── " + name + " 스폰 기록 (" + lines.size() + "줄"
                + (from > 0 ? ", 최근 " + (lines.size() - from) + "줄만. 전부: /" + label + " " + name : "")
                + ") ──", NamedTextColor.GOLD));
        sender.sendMessage(entry(Component.text("★ 맨 처음 스폰 지점: ", NamedTextColor.YELLOW),
                first == null || first[1].isEmpty() ? "기록 없음" : first[1]));
        for (int i = from; i < lines.size(); i++) sender.sendMessage(entry(Component.empty(), lines.get(i)));
        return true;
    }

    /** 모두의 {uuid, 닉네임, 처음 스폰 지점 문자열}, 닉네임 순 */
    private List<String[]> allFirstSpawns() {
        List<String[]> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(statsDir)) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".yml"))::iterator) {
                var y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(f.toFile());
                String first = y.getString("spawn.first", "");
                if (first.isEmpty()) continue;
                String id = f.getFileName().toString().replace(".yml", "");
                out.add(new String[]{id, y.getString("name", id), first});
            }
        } catch (IOException ignored) {
            // 통계 폴더가 없음
        }
        out.sort((a, b) -> a[1].compareToIgnoreCase(b[1]));
        return out;
    }

    /** gss spawns: 모두의 맨 처음 스폰 지점 */
    public void listFirstSpawns(java.util.function.Consumer<String> out) {
        List<String[]> all = allFirstSpawns();
        out.accept("[GSS] 맨 처음 스폰 지점 " + all.size() + "명 (BlueMap 마커 파일: gss spawns export)");
        for (String[] s : all) out.accept("  " + s[1] + ": " + s[2]);
    }

    /** gss spawns export: BlueMap 지도 설정(maps/world.conf)에 붙여 넣을 marker-sets */
    public void exportBlueMap(java.util.function.Consumer<String> out) {
        List<String[]> all = allFirstSpawns();
        StringBuilder b = new StringBuilder();
        String now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Seoul"))
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        b.append("# GSS 맨 처음 스폰 지점 (gss spawns export, ").append(now).append(" 기준)\n");
        b.append("# BlueMap 오버월드 지도 설정 파일의 맨 아래에 이 파일 내용을 전부 붙여 넣으세요.\n");
        b.append("#   BlueMap CLI: config/maps/overworld.conf   /   서버 플러그인: plugins/BlueMap/maps/world.conf\n");
        b.append("marker-sets: {\n  gss-first-spawns: {\n    label: \"첫 스폰 지점\"\n    toggleable: true\n")
                .append("    default-hidden: false\n    sorting: 0\n    markers: {\n");
        int count = 0;
        for (String[] s : all) {
            Matcher m = PLACE.matcher(s[2]);
            if (!m.find() || !m.group(1).equals("오버월드")) continue;
            count++;
            String name = hocon(s[1]);
            b.append("      spawn-").append(s[0]).append(": {\n")
                    .append("        type: \"poi\"\n")
                    .append("        position: { x: ").append(Integer.parseInt(m.group(2)) + 0.5)
                    .append(", y: ").append(m.group(3)).append(", z: ").append(Integer.parseInt(m.group(4)) + 0.5).append(" }\n")
                    .append("        label: \"").append(name).append("\"\n")
                    .append("        detail: \"<b>").append(name).append("</b><br>처음 스폰: ").append(hocon(s[2])).append("\"\n")
                    .append("      }\n");
        }
        b.append("    }\n  }\n}\n");
        Path file = plugin.getDataFolder().toPath().resolve("bluemap").resolve("첫스폰-markers.conf");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, b.toString(), StandardCharsets.UTF_8);
            out.accept("[GSS] 첫 스폰 마커 " + count + "개를 저장했습니다: " + plugin.getDataFolder().toPath().relativize(file)
                    + " (plugins/GroupSurvivalSystem/ 안)");
            out.accept("[GSS] 이 내용을 BlueMap 오버월드 지도 설정(CLI: config/maps/overworld.conf, 플러그인: plugins/BlueMap/maps/world.conf) 맨 아래에 붙여 넣고 BlueMap 을 다시 켜세요.");
        } catch (IOException e) {
            out.accept("[GSS] 저장하지 못했습니다: " + e.getMessage());
        }
    }

    /** HOCON 문자열 안에 넣을 수 있게 */
    private static String hocon(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** stats/<uuid>.yml 에서 닉네임이 같은 플레이어의 {닉네임, 처음 스폰 지점} (대소문자 무시) */
    private String[] firstSpawn(String name) {
        try (Stream<Path> files = Files.list(statsDir)) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".yml"))::iterator) {
                var y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(f.toFile());
                String n = y.getString("name", "");
                if (n.equalsIgnoreCase(name)) return new String[]{n, y.getString("spawn.first", "")};
            }
        } catch (IOException ignored) {
            // 통계 폴더가 없음
        }
        return null;
    }

    /** 한 줄 + 좌표마다 [이동] 버튼 */
    private Component entry(Component prefix, String line) {
        Component out = prefix.append(Component.text(line, NamedTextColor.WHITE));
        Matcher m = PLACE.matcher(line);
        while (m.find()) {
            World world = world(m.group(1));
            if (world == null) continue;
            String x = m.group(2), z = m.group(4);
            String cmd = "/스폰이동 " + world.getName() + " " + x + " " + z;
            out = out.append(Component.text(" [이동]", NamedTextColor.AQUA)
                    .clickEvent(ClickEvent.runCommand(cmd))
                    .hoverEvent(HoverEvent.showText(Component.text(m.group(1) + " " + x + ", " + z
                            + " 의 맨 꼭대기 블록 위로 이동", NamedTextColor.GRAY))));
        }
        return out;
    }

    private boolean teleport(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("게임 안에서만 쓸 수 있습니다.");
            return true;
        }
        // OP 가 아니면 관전 모드에서만 (서바이벌로 아무 데나 순간이동하는 것을 막음)
        if (!player.isOp() && player.getGameMode() != org.bukkit.GameMode.SPECTATOR) {
            player.sendMessage(Component.text("관전 모드에서만 이동할 수 있습니다.", NamedTextColor.RED));
            return true;
        }
        if (args.length < 3) {
            player.sendMessage(Component.text("사용법: /스폰이동 <월드> <x> <z>", NamedTextColor.GRAY));
            return true;
        }
        World world = plugin.getServer().getWorld(args[0]);
        int x, z;
        try {
            x = Integer.parseInt(args[1]);
            z = Integer.parseInt(args[2]);
        } catch (NumberFormatException e) {
            player.sendMessage(Component.text("좌표는 정수로: /스폰이동 <월드> <x> <z>", NamedTextColor.RED));
            return true;
        }
        if (world == null) {
            player.sendMessage(Component.text("없는 월드: " + args[0], NamedTextColor.RED));
            return true;
        }
        // 청크를 비동기로 불러온 뒤 그 칸의 맨 꼭대기 블록(공기 아닌 가장 높은 블록) 위로
        world.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> {
            int top = world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
            Location to = new Location(world, x + 0.5, top + 1, z + 0.5, player.getYaw(), player.getPitch());
            player.teleportAsync(to, PlayerTeleportEvent.TeleportCause.COMMAND).thenAccept(ok -> {
                if (!ok) {
                    player.sendMessage(Component.text("이동하지 못했습니다.", NamedTextColor.RED));
                    return;
                }
                player.sendMessage(Component.text("이동: " + label(world) + " " + x + ", " + (top + 1) + ", " + z
                        + " (맨 꼭대기 블록 위)", NamedTextColor.GREEN));
                log.write("시스템/스폰이동.log", FileLog.line(player, to, "스폰 기록에서 이동"));
            });
        });
        return true;
    }

    /** 닉네임으로 스폰.log 찾기 (대소문자 무시) */
    private Path findLog(String name) {
        Path exact = playerDir.resolve(FileLog.safeName(name)).resolve("스폰.log");
        if (Files.isRegularFile(exact)) return exact;
        try (Stream<Path> dirs = Files.list(playerDir)) {
            return dirs.filter(d -> d.getFileName().toString().equalsIgnoreCase(FileLog.safeName(name)))
                    .map(d -> d.resolve("스폰.log")).filter(Files::isRegularFile).findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private World world(String label) {
        World.Environment env = switch (label) {
            case "네더" -> World.Environment.NETHER;
            case "엔드" -> World.Environment.THE_END;
            default -> World.Environment.NORMAL;
        };
        for (World world : plugin.getServer().getWorlds()) if (world.getEnvironment() == env) return world;
        return null;
    }

    private static String label(World world) {
        return switch (world.getEnvironment()) {
            case NETHER -> "네더";
            case THE_END -> "엔드";
            default -> "오버월드";
        };
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        List<String> out = new ArrayList<>();
        if (command.getName().equals("스폰이동")) {
            if (args.length == 1) for (World w : plugin.getServer().getWorlds()) out.add(w.getName());
            return out;
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            try (Stream<Path> dirs = Files.list(playerDir)) {
                dirs.filter(d -> Files.isRegularFile(d.resolve("스폰.log")))
                        .map(d -> d.getFileName().toString())
                        .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix)).sorted().forEach(out::add);
            } catch (IOException ignored) {
                // 기록 폴더가 아직 없음
            }
        } else if (args.length == 2) {
            out.add("최근");
        }
        return out;
    }
}
