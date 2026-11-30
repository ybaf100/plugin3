package dev.groupsurvival.gss.feature;

import dev.groupsurvival.gss.util.ActionBars;
import io.papermc.paper.event.block.VaultChangeStateEvent;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Vault;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 시련의 회당 금고(일반·불길한) 쿨타임.
 * 바닐라는 한 플레이어가 금고 하나를 한 번만 열 수 있음. 여기서는 연 뒤 cooldown-minutes(기본 60분)가 지나면
 * 그 금고의 "보상받은 플레이어" 목록에서 빼서 다시 열 수 있게 함.
 * - 연 시각은 vaults.yml 에 저장 (재시작해도 유지). 금고 청크가 로드돼 있지 않으면 로드될 때 처리
 * - 쿨타임 중에 우클릭하면 남은 시간을 액션바로 알려 줌
 * - 이 기능 전에 이미 열었던 금고(연 시각을 모름)는 우클릭하는 순간 다시 열 수 있게 풀어 줌
 */
public final class VaultCooldownFeature implements Listener {

    private record Entry(String world, int x, int y, int z, UUID player, long openedAt) {
        boolean at(Block block) {
            return block.getWorld().getName().equals(world) && block.getX() == x && block.getY() == y && block.getZ() == z;
        }
    }

    private final JavaPlugin plugin;
    private final long cooldownMillis;
    private final File file;
    private final List<Entry> entries = new ArrayList<>();

    public VaultCooldownFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.cooldownMillis = Math.max(1, plugin.getConfig().getLong("vault.cooldown-minutes", 60)) * 60_000L;
        this.file = new File(plugin.getDataFolder(), "vaults.yml");
        load();
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::releaseExpired, 20L * 30, 20L * 30);
    }

    /** 열쇠를 넣어 금고가 열리는 순간 기록 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onUnlock(VaultChangeStateEvent event) {
        if (event.getNewState() != org.bukkit.block.data.type.Vault.State.UNLOCKING || event.getPlayer() == null) return;
        Block block = event.getBlock();
        UUID id = event.getPlayer().getUniqueId();
        entries.removeIf(e -> e.at(block) && e.player().equals(id));
        entries.add(new Entry(block.getWorld().getName(), block.getX(), block.getY(), block.getZ(), id, System.currentTimeMillis()));
        save();
    }

    /** 우클릭: 쿨타임 중이면 남은 시간 안내, 연 시각을 모르는 예전 기록이면 바로 풀어 줌 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        Block block = event.getClickedBlock();
        if (block.getType() != Material.VAULT) return;
        if (!(block.getState() instanceof Vault vault)) return;
        Player player = event.getPlayer();
        if (!vault.hasRewardedPlayer(player.getUniqueId())) return;
        Entry entry = null;
        for (Entry e : entries) if (e.at(block) && e.player().equals(player.getUniqueId())) entry = e;
        long now = System.currentTimeMillis();
        if (entry == null || now - entry.openedAt() >= cooldownMillis) {
            release(vault, player.getUniqueId());
            if (entry != null) {
                entries.remove(entry);
                save();
            }
            return;
        }
        long left = cooldownMillis - (now - entry.openedAt());
        long minutes = (left + 59_999) / 60_000;
        ActionBars.send(player, Component.text("이 금고는 " + minutes + "분 뒤에 다시 열 수 있습니다", NamedTextColor.YELLOW));
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        String world = event.getWorld().getName();
        int cx = event.getChunk().getX(), cz = event.getChunk().getZ();
        boolean any = entries.stream().anyMatch(e -> e.world().equals(world) && e.x() >> 4 == cx && e.z() >> 4 == cz);
        if (any) plugin.getServer().getScheduler().runTask(plugin, this::releaseExpired);
    }

    /** 쿨타임이 지난 기록: 금고 청크가 로드돼 있으면 보상받은 목록에서 빼기 */
    private void releaseExpired() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (now - e.openedAt() < cooldownMillis) continue;
            World world = plugin.getServer().getWorld(e.world());
            if (world == null) {
                it.remove();
                changed = true;
                continue;
            }
            if (!world.isChunkLoaded(e.x() >> 4, e.z() >> 4)) continue; // 로드될 때 처리
            BlockState state = world.getBlockAt(e.x(), e.y(), e.z()).getState();
            if (state instanceof Vault vault) release(vault, e.player());
            it.remove();
            changed = true;
        }
        if (changed) save();
    }

    private static void release(Vault vault, UUID player) {
        if (vault.removeRewardedPlayer(player)) vault.update(true, false);
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        for (String line : yaml.getStringList("opened")) {
            String[] p = line.split(";");
            if (p.length != 6) continue;
            try {
                entries.add(new Entry(p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                        UUID.fromString(p[4]), Long.parseLong(p[5])));
            } catch (IllegalArgumentException ignored) {
                // 잘못된 줄은 무시
            }
        }
    }

    private void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        List<String> lines = new ArrayList<>();
        for (Entry e : entries) lines.add(e.world() + ";" + e.x() + ";" + e.y() + ";" + e.z() + ";" + e.player() + ";" + e.openedAt());
        yaml.set("opened", lines);
        try {
            yaml.save(file);
        } catch (IOException ex) {
            plugin.getLogger().warning("vaults.yml 저장 실패: " + ex.getMessage());
        }
    }
}
