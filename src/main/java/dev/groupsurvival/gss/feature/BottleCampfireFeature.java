package dev.groupsurvival.gss.feature;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.CampfireRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 숨은 기능: 모닥불(영혼 모닥불 포함)에 유리병을 우클릭하면 고기처럼 올라가고, cook-seconds(기본 10초) 뒤에 유리병이 그대로 튀어나옴.
 * 모닥불 조리법을 하나 추가하는 방식이라 바닐라 모닥불 동작(4칸, 불 꺼지면 멈춤 등)을 그대로 따름. 레시피 책에는 나오지 않음.
 */
public final class BottleCampfireFeature {

    private final JavaPlugin plugin;
    private final NamespacedKey key;

    public BottleCampfireFeature(JavaPlugin plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "bottle_campfire");
    }

    public void start() {
        int seconds = Math.max(1, plugin.getConfig().getInt("hidden.bottle-campfire.cook-seconds", 10));
        CampfireRecipe recipe = new CampfireRecipe(key, new ItemStack(Material.GLASS_BOTTLE),
                new RecipeChoice.MaterialChoice(Material.GLASS_BOTTLE), 0f, seconds * 20);
        plugin.getServer().removeRecipe(key);
        plugin.getServer().addRecipe(recipe);
    }

    public void stop() {
        plugin.getServer().removeRecipe(key);
    }
}
