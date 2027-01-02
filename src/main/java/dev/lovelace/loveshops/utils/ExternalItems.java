package dev.lovelace.loveshops.utils;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Items of sibling plugins that have no hard dependency here: everything goes through reflection and every failure is
 * a quiet {@code null} (the caller skips the entry), logged once per id so a missing plugin does not flood the console.
 *
 * <pre>
 *   lovebrew:&lt;recipeId&gt;:&lt;stars&gt;          a finished drink (LoveBrewing API {@code createBeverageItem(String, int)})
 *   lovebrew:recipe_scroll:&lt;recipeId&gt;   a recipe scroll (LoveBrewing RecipeManager + RecipeShopItem)
 *   lovetweaks:book:&lt;enchant&gt;:&lt;level&gt;    a LoveTweaks enchant book ({@code CustomEnchantManager#createEnchantedBook})
 *   lovetweaks:purification             the purification potion (LoveTweaks {@code PurificationPotion.create()})
 *   loveessential:traveler_ticket       the traveler ticket (LoveEssentialService#travelerTicket)
 *   loveadaptation:potion:&lt;1|2&gt;         the adaptation potion of that level (LoveAdaptation PotionManager)
 *   executableitems:&lt;id&gt;                 an ExecutableItems item
 * </pre>
 */
public final class ExternalItems {
    private static final java.util.Set<String> LOGGED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private ExternalItems() {
    }

    /** Whether {@code id} belongs to a sibling plugin handled here (and must not fall through to ItemsAdder). */
    public static boolean handles(@Nullable String id) {
        if (id == null) return false;
        String s = id.trim().toLowerCase(Locale.ROOT);
        return s.startsWith("lovebrew:") || s.equals("lovetweaks:purification") || s.startsWith("lovetweaks:book:")
                || s.equals("loveessential:traveler_ticket") || s.startsWith("executableitems:") || s.startsWith("loveadaptation:potion:");
    }

    /** The item, or {@code null} when the plugin / recipe / API is not there. Main thread only. */
    @Nullable
    public static ItemStack resolve(@Nullable String id, int amount) {
        if (!handles(id)) return null;
        String raw = id.trim();
        String[] parts = raw.split(":");
        ItemStack stack = null;
        try {
            switch (parts[0].toLowerCase(Locale.ROOT)) {
                case "lovebrew" -> stack = brew(parts);
                case "lovetweaks" -> stack = parts.length > 2 ? enchantBook(parts) : purification();
                case "loveessential" -> stack = travelerTicket();
                case "loveadaptation" -> stack = adaptation(parts);
                case "executableitems" -> stack = parts.length == 2 ? executableItem(parts[1].trim()) : null;
                default -> { }
            }
        } catch (Throwable t) {
            logOnce(raw, "failed: " + t);
        }
        if (stack == null) {
            logOnce(raw, "not available (plugin, recipe or API missing), the entry is skipped");
            return null;
        }
        stack = stack.clone();
        stack.setAmount(Math.max(1, amount));
        return stack;
    }

    /** Pure parsing of {@code lovebrew:<recipe>:<stars>}; empty for anything else. Stars are clamped to 1..5. */
    public static Optional<Drink> parseDrink(String[] parts) {
        if (parts.length != 3 || !"lovebrew".equalsIgnoreCase(parts[0]) || parts[1].isBlank()) return Optional.empty();
        if ("recipe_scroll".equalsIgnoreCase(parts[1])) return Optional.empty();
        try {
            int stars = Integer.parseInt(parts[2].trim());
            return Optional.of(new Drink(parts[1].trim(), Math.max(1, Math.min(5, stars))));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    public record Drink(String recipeId, int stars) {
    }

    private static ItemStack brew(String[] parts) throws Exception {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveBrewing");
        if (plugin == null || !plugin.isEnabled()) return null;
        Object api = service(plugin, "dev.lovelace.lovebrew.api.BreweryAPI");
        if (api == null) return null;
        if (parts.length == 3 && "recipe_scroll".equalsIgnoreCase(parts[1])) {
            // The public API has no scroll factory: go through the recipe manager and the scroll item class.
            Object recipes = plugin.getClass().getMethod("getRecipeManager").invoke(plugin);
            Object found = recipes.getClass().getMethod("getRecipe", String.class).invoke(recipes, parts[2].trim());
            if (!(found instanceof Optional<?> opt) || opt.isEmpty()) return null;
            Class<?> recipeType = Class.forName("dev.lovelace.lovebrew.models.Recipe", true, plugin.getClass().getClassLoader());
            Class<?> shopItem = Class.forName("dev.lovelace.lovebrew.items.RecipeShopItem", true, plugin.getClass().getClassLoader());
            return (ItemStack) shopItem.getMethod("createRecipeScroll", recipeType, String.class).invoke(null, opt.get(), null);
        }
        Optional<Drink> drink = parseDrink(parts);
        if (drink.isEmpty()) return null;
        Method m = find(api, "createBeverageItem", String.class, int.class);
        return m == null ? null : (ItemStack) m.invoke(api, drink.get().recipeId(), drink.get().stars());
    }

    private static ItemStack purification() throws Exception {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveTweaks");
        if (plugin == null || !plugin.isEnabled()) return null;
        Class<?> type = Class.forName("me.lovelace.loveTweaks.items.PurificationPotion", true, plugin.getClass().getClassLoader());
        return (ItemStack) type.getMethod("create").invoke(null);
    }

    private static ItemStack enchantBook(String[] parts) throws Exception {
        if (parts.length != 4) return null;
        Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveTweaks");
        if (plugin == null || !plugin.isEnabled()) return null;
        Class<?> type = Class.forName("me.lovelace.loveTweaks.enchantments.CustomEnchantType", true, plugin.getClass().getClassLoader());
        Object enchant = null;
        for (Object constant : type.getEnumConstants()) {
            if (((Enum<?>) constant).name().equalsIgnoreCase(parts[2].trim())) enchant = constant;
        }
        if (enchant == null) return null;
        Object manager = plugin.getClass().getMethod("getCustomEnchantManager").invoke(plugin);
        Method m = manager.getClass().getMethod("createEnchantedBook", type, int.class);
        return (ItemStack) m.invoke(manager, enchant, Integer.parseInt(parts[3].trim()));
    }

    private static ItemStack travelerTicket() throws Exception {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveEssential");
        if (plugin == null || !plugin.isEnabled()) return null;
        Object api = service(plugin, "dev.lovelace.loveessential.api.LoveEssentialService");
        if (api == null) return null;
        Method m = find(api, "travelerTicket");
        if (m == null) return null;
        Object result = m.invoke(api);
        if (result instanceof Optional<?> opt) return opt.filter(ItemStack.class::isInstance).map(ItemStack.class::cast).orElse(null);
        return result instanceof ItemStack s ? s : null;
    }

    private static ItemStack adaptation(String[] parts) throws Exception {
        if (parts.length != 3) return null;
        int level = "2".equals(parts[2].trim()) ? 2 : "1".equals(parts[2].trim()) ? 1 : 0;
        if (level == 0) return null;
        Plugin plugin = Bukkit.getPluginManager().getPlugin("LoveAdaptation");
        if (plugin == null || !plugin.isEnabled()) return null;
        ClassLoader loader = plugin.getClass().getClassLoader();
        Object manager = Class.forName("me.lovelace.LoveAdaptation.managers.PluginManager", true, loader).getMethod("getInstance").invoke(null);
        Object potions = manager.getClass().getMethod("getPotionManager").invoke(manager);
        return (ItemStack) potions.getClass().getMethod("createAdaptationPotion", int.class).invoke(potions, level);
    }

    private static ItemStack executableItem(String id) throws Exception {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("ExecutableItems");
        if (plugin == null || !plugin.isEnabled()) return null;
        Class<?> api = Class.forName("com.ssomar.score.api.executableitems.ExecutableItemsAPI", true, plugin.getClass().getClassLoader());
        var getManager = api.getMethod("getExecutableItemsManager");
        Object manager = getManager.invoke(null);
        if (manager == null) return null;
        Object found = getManager.getReturnType().getMethod("getExecutableItem", String.class).invoke(manager, id);
        if (!(found instanceof Optional<?> item) || item.isEmpty()) return null;
        Class<?> type = Class.forName("com.ssomar.score.api.executableitems.config.ExecutableItemInterface", true, api.getClassLoader());
        Object stack = type.getMethod("buildItem", int.class, Optional.class).invoke(item.get(), 1, Optional.empty());
        return stack instanceof ItemStack built && !built.getType().isAir() ? built : null;
    }

    /** A service of another plugin by class name, loaded through that plugin's class loader. */
    @Nullable
    private static Object service(Plugin owner, String className) throws Exception {
        Class<?> type = Class.forName(className, true, owner.getClass().getClassLoader());
        return Bukkit.getServicesManager().load(type);
    }

    @Nullable
    private static Method find(Object target, String name, Class<?>... args) {
        try {
            return target.getClass().getMethod(name, args);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static void logOnce(String id, String message) {
        if (LOGGED.add(id)) {
            Logger.getLogger("LoveShop").warning("Предмет '" + id + "': " + message);
        }
    }
}
