package dev.groupsurvival.gss.feature;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 서버 종료(마무리) 모드: 접속하는 플레이어를 모두 바로 관전 모드로 (closing.spectator-on-join).
 * 켤 때 이미 접속해 있는 플레이어도 관전 모드로.
 */
public final class ClosingFeature implements Listener {

    private final JavaPlugin plugin;
    private final String message;

    public ClosingFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.message = plugin.getConfig().getString("closing.message", "&7서버가 종료되어 관전 모드로 접속했습니다.");
        plugin.getLogger().info("서버 종료 모드: 접속하는 플레이어는 모두 관전 모드가 됩니다 (closing.spectator-on-join)");
        for (Player player : plugin.getServer().getOnlinePlayers()) apply(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        apply(event.getPlayer());
    }

    private void apply(Player player) {
        if (player.getGameMode() != GameMode.SPECTATOR) player.setGameMode(GameMode.SPECTATOR);
        if (message != null && !message.isEmpty()) {
            player.sendMessage(LegacyComponentSerializer.legacyAmpersand().deserialize(message));
        }
    }
}
