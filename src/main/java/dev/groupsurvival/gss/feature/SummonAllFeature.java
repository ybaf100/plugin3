package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.FileLog;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jetbrains.annotations.NotNull;

/**
 * 관리자(OP)용 /모두소환: 접속 중인 다른 플레이어를 모두 내 위치로 순간이동.
 * 기록: logs/시스템/모두소환.log
 */
public final class SummonAllFeature implements TabExecutor {

    private final FileLog log;

    public SummonAllFeature(FileLog log) {
        this.log = log;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player me)) {
            sender.sendMessage("게임 안에서만 쓸 수 있습니다.");
            return true;
        }
        Location to = me.getLocation();
        int count = 0;
        for (Player player : me.getServer().getOnlinePlayers()) {
            if (player.equals(me)) continue;
            count++;
            player.teleportAsync(to, PlayerTeleportEvent.TeleportCause.COMMAND).thenAccept(ok -> {
                if (ok) player.sendMessage(Component.text("관리자에게 소환되었습니다.", NamedTextColor.YELLOW));
            });
        }
        me.sendMessage(Component.text(count == 0 ? "소환할 다른 플레이어가 없습니다."
                : "접속 중인 " + count + "명을 내 위치로 불렀습니다.", NamedTextColor.GREEN));
        log.write("시스템/모두소환.log", FileLog.line(me, to, count + "명 소환"));
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        return List.of();
    }
}
