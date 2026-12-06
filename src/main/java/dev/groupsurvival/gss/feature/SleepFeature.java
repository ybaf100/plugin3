package dev.groupsurvival.gss.feature;

import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 밤 넘기기: 접속 중인 플레이어의 sleep.players-percentage %(기본 70)가 자면 밤이 넘어감.
 * 바닐라 게임 규칙(players_sleeping_percentage)을 모든 월드에 적용. "N/M명 자는 중" 안내는 인원이 드러나서 숨김 (AnonymityPacketListener).
 */
public final class SleepFeature implements Listener {

    private final int percentage;

    public SleepFeature(JavaPlugin plugin) {
        this.percentage = Math.max(0, Math.min(100, plugin.getConfig().getInt("sleep.players-percentage", 70)));
        for (World world : plugin.getServer().getWorlds()) apply(world);
        plugin.getLogger().info("밤 넘기기: 접속자의 " + percentage + "%가 자면 밤이 넘어갑니다.");
    }

    private void apply(World world) {
        Integer now = world.getGameRuleValue(GameRules.PLAYERS_SLEEPING_PERCENTAGE);
        if (now == null || now != percentage) world.setGameRule(GameRules.PLAYERS_SLEEPING_PERCENTAGE, percentage);
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        apply(event.getWorld());
    }
}
