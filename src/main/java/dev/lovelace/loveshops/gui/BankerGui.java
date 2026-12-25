package dev.lovelace.loveshops.gui;

import dev.lovelace.lovecore.api.economy.Denomination;
import dev.lovelace.lovecore.api.economy.LoveEconomy;
import dev.lovelace.loveshops.LoveShops;
import dev.lovelace.loveshops.textures.HeadTextures;
import dev.lovelace.loveshops.utils.CoinFormat;
import dev.lovelace.loveshops.managers.LangManager;
import dev.lovelace.loveshops.utils.GuiUtils;
import dev.lovelace.loveshops.utils.LoreBlocks;
import dev.lovelace.loveshops.utils.MessageUtils;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Банкир — обмен номиналов через слот депозита.
 * Использует реальные предметы монет ItemsAdder / LoveEconomy вместо голов игроков.
 */
public class BankerGui {

    public static final String TITLE = "Банкир";
    public static final String DENOM_KEY = "banker_denom_value";
    public static final String ACTION_KEY = "banker_action";
    public static final int SLOT_DEPOSIT = 11;
    public static final int SLOT_INFO = 0;
    public static final int SLOT_CLOSE = 35;
    /** Control buttons live in the Header, slots 2-7; two tabs are centred on 3 and 5 (gui_gen RULE 4). */
    public static final int SLOT_TAB_EXCHANGE = 3;
    public static final int SLOT_TAB_DEPOSIT = 5;
    /**
     * Deposit tab: four items in one work row go on 10, 12, 14, 16 (gui_gen RULE 6): the shared coin table, invest,
     * status, withdraw. The exchange tab keeps its older wiring (table on 11, options 13-16 and 22-25): the slots are
     * tied to money handling, so it was not reshuffled without the owner's say.
     */
    public static final int SLOT_DEPOSIT_TAB_TABLE = 10;
    public static final int SLOT_INVEST = 12;
    public static final int SLOT_STATUS = 14;
    public static final int SLOT_WITHDRAW = 16;
    public static final int[] OPTION_SLOTS = {13, 14, 15, 16, 22, 23, 24, 25};

    /** Which half of the menu the player looks at. */
    public enum Tab { EXCHANGE, DEPOSIT }

    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    // ItemsAdder CustomStack reflection
    private static Method iaGetInstance = null;
    private static Method iaGetItemStack = null;
    private static boolean iaChecked = false;

    public static final class Holder implements org.bukkit.inventory.InventoryHolder {
        private final UUID owner;
        private Inventory inventory;
        private Holder(UUID owner) { this.owner = owner; }
        @Override public Inventory getInventory() { return inventory; }
    }

    public static boolean owns(Inventory inventory, Player player) {
        return inventory != null && inventory.getHolder() instanceof Holder holder
                && holder.owner.equals(player.getUniqueId());
    }

    private final LoveShops plugin;
    private final Player player;

    public BankerGui(LoveShops plugin, Player player) {
        this.plugin = plugin;
        this.player = player;
    }

    public void open() {
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        if (economy == null) {
            MessageUtils.event(player, "<red>Экономика недоступна.</red>");
            return;
        }
        Session session = SESSIONS.computeIfAbsent(player.getUniqueId(), id -> new Session());
        if (!session.lock.compareAndSet(false, true)) {
            MessageUtils.event(player, "<red>Подождите, операция ещё выполняется.</red>");
            return;
        }
        try {
            Holder holder = new Holder(player.getUniqueId());
            Inventory inv = Bukkit.createInventory(holder, 36, MessageUtils.parse("<dark_green>" + TITLE + "</dark_green>"));
            holder.inventory = inv;
            session.economy = economy;
            ItemStack filler = GuiUtils.createFiller();
            for (int i = 0; i <= 8; i++) inv.setItem(i, filler);
            for (int i = 27; i < 36; i++) inv.setItem(i, filler);
            // Slot 0 is the banker NPC head and also the rules / rates switch (renderContent fills it).
            inv.setItem(SLOT_CLOSE, GuiUtils.createCustomHead(HeadTextures.BUTTON_CLOSE, lang().text("gui.close"),
                    lang().lines("gui.banker.close-lore")));
            renderContent(inv, economy, session);
            // Mark the replacement before Bukkit closes the old view. Only the active
            // inventory may settle this escrow; a boolean cannot identify delayed closes.
            session.inventory = inv;
            try {
                player.openInventory(inv);
            } finally {
                // Another plugin may cancel InventoryOpenEvent after closing the old
                // view. Any retained escrow must then be returned immediately.
                if (player.getOpenInventory().getTopInventory() != inv) onClose(plugin, player);
            }
        } finally {
            session.lock.set(false);
        }
    }

    public static void refresh(LoveShops plugin, Player player) {
        Session session = SESSIONS.get(player.getUniqueId());
        Inventory inventory = player.getOpenInventory().getTopInventory();
        // A queued refresh must not reopen a menu the player has already closed.
        if (session == null || session.inventory != inventory || !owns(inventory, player)) return;
        LoveEconomy economy = plugin.getEconomy().orElse(session.economy);
        if (economy == null) return;
        new BankerGui(plugin, player).renderContent(inventory, economy, session);
        player.updateInventory();
    }

    void renderContent(Inventory inv, LoveEconomy economy, Session session) {
        String currency = economy.currencyName();
        int feePercent = plugin.getBankerManager().getFeePercent(player.getUniqueId());
        boolean personal = plugin.getBankerManager().hasOverride(player.getUniqueId());
        boolean depositsOn = plugin.getBankerManager().tabsVisible(player.getUniqueId());
        if (!depositsOn) session.tab = Tab.EXCHANGE;
        if (depositsOn) {
            inv.setItem(SLOT_TAB_EXCHANGE, tabItem(Tab.EXCHANGE, session.tab));
            inv.setItem(SLOT_TAB_DEPOSIT, tabItem(Tab.DEPOSIT, session.tab));
        }
        inv.setItem(SLOT_INFO, session.tab == Tab.DEPOSIT
                ? depositInfoItem(economy, feePercent)
                : infoItem(economy, session.deposited, feePercent, personal, currency, session.showExchangeRates));
        // The whole work zone is rebuilt on every render, so nothing of the other tab is left behind.
        for (int slot = 10; slot <= 16; slot++) inv.setItem(slot, null);
        for (int slot = 19; slot <= 25; slot++) inv.setItem(slot, null);
        inv.setItem(session.tab == Tab.DEPOSIT ? SLOT_DEPOSIT_TAB_TABLE : SLOT_DEPOSIT,
                depositItem(economy, session.deposited, currency));
        if (session.tab == Tab.DEPOSIT) {
            renderDepositTab(inv, economy, session, feePercent);
            return;
        }
        if (session.deposited <= 0) return;
        List<Denomination> dens = new ArrayList<>(economy.denominations());
        dens.sort(Comparator.comparingLong(Denomination::value).reversed());
        long maxDenomValue = dens.isEmpty() ? 0 : dens.get(0).value();
        long minDenomValue = dens.isEmpty() ? 0 : dens.get(dens.size() - 1).value();

        int idx = 0;
        for (Denomination den : dens) {
            if (idx >= OPTION_SLOTS.length) break;
            long unit = den.value();
            if (unit <= 0 || unit > session.deposited) continue;

            // Если внесены монеты только одного номинала — нельзя разменивать монету на саму себя
            if (session.minInputUnit == session.maxInputUnit && unit == session.maxInputUnit) {
                continue;
            }

            // Незеритовая монета (максимальный номинал) — если внесён только незерит, нельзя брать незерит
            if (unit == maxDenomValue && session.minInputUnit == maxDenomValue) {
                continue;
            }

            // Медная монета (минимальный номинал) — если внесена только медь, нельзя брать медь
            if (unit == minDenomValue && session.maxInputUnit == minDenomValue) {
                continue;
            }

            long maxCount = session.deposited / unit;
            if (maxCount <= 0) continue;
            inv.setItem(OPTION_SLOTS[idx++], optionButton(den, maxCount, unit, feePercent, currency));
        }
    }

    private LangManager lang() {
        return plugin.getLangManager();
    }

    private ItemStack infoItem(LoveEconomy economy, long deposited, int feePercent, boolean personal, String currency, boolean showRates) {
        List<String> lore = new ArrayList<>();
        String title;
        if (showRates) {
            title = lang().text("gui.banker.info-rates");
            lore.add(lang().text("gui.banker.rates-subtitle"));
            lore.add("");
            List<Denomination> dens = new ArrayList<>(economy.denominations());
            dens.sort(Comparator.comparingLong(Denomination::value).reversed());
            if (dens.size() > 1) {
                // Показываем размен для каждого номинала, кроме самого младшего (меди)
                for (int i = 0; i < dens.size() - 1; i++) {
                    Denomination higher = dens.get(i);
                    lore.add(lang().text("gui.banker.rates-section", "coin", getCoinGlyph(higher) + " " + getCoinName(higher)));
                    List<String> parts = new ArrayList<>();
                    for (int j = i + 1; j < dens.size(); j++) {
                        Denomination lower = dens.get(j);
                        if (lower.value() <= 0) continue;
                        long ratio = higher.value() / lower.value();
                        parts.add(lang().text("gui.banker.rates-part", "coin", getCoinGlyph(lower), "ratio", String.valueOf(ratio)));
                    }
                    lore.add("  " + String.join(lang().text("gui.banker.rates-separator"), parts));
                    lore.add("");
                }
            }
            lore.addAll(LoreBlocks.clicks(lang().style(), LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.rates-click"))));
        } else {
            title = lang().text("gui.banker.info-rules");
            lore.addAll(lang().lines("gui.banker.rules-lore", "fee", String.valueOf(feePercent),
                    "personal", personal ? lang().text("gui.banker.fee-personal") : ""));
        }
        ItemStack item = GuiUtils.createCustomHead(HeadTextures.NPC_HEADER, title, lore);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "info");
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack depositItem(LoveEconomy economy, long deposited, String currency) {
        if (deposited <= 0) {
            ItemStack empty = GuiUtils.createCustomHead(HeadTextures.BANKER_DEPOSIT_EMPTY,
                    lang().text("gui.banker.deposit-empty"),
                    lang().lines("gui.banker.deposit-empty-lore"));
            ItemMeta meta = empty.getItemMeta();
            if (meta != null) {
                meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "deposit");
                empty.setItemMeta(meta);
            }
            return empty;
        }

        List<Component> lore = new ArrayList<>();
        for (String line : lang().lines("gui.banker.deposit-filled-lore")) lore.add(GuiUtils.line(player, line));
        for (Component line : CoinFormat.formatGlyphLines(economy, deposited)) lore.add(Component.text("  ").append(line));
        for (String line : LoreBlocks.clicks(lang().style(),
                LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.deposit-filled-click")))) {
            lore.add(GuiUtils.line(player, line));
        }

        ItemStack filled = GuiUtils.createCustomHead(HeadTextures.BANKER_DEPOSIT_FILLED,
                lang().text("gui.banker.deposit-filled"),
                List.of());
        ItemMeta meta = filled.getItemMeta();
        if (meta != null) {
            meta.lore(lore);
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "deposit");
            filled.setItemMeta(meta);
        }
        return filled;
    }

    private static long nowSeconds() {
        return System.currentTimeMillis() / 1000L;
    }

    private ItemStack tabItem(Tab tab, Tab current) {
        boolean exchange = tab == Tab.EXCHANGE;
        long hours = Math.max(1L, plugin.getConfig().getLong("banker.deposit.interval-hours", 12L));
        String key = exchange ? "gui.banker.tab-exchange" : "gui.banker.tab-deposit";
        List<String> lore = new ArrayList<>(lang().lines(key + "-lore", "hours", String.valueOf(hours)));
        boolean open = tab == current;
        if (open) {
            lore.add(LoreBlocks.separator(lang().style()));
            lore.add(lang().text("gui.banker.tab-open"));
        } else {
            lore.addAll(LoreBlocks.clicks(lang().style(),
                    LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.tab-click"))));
        }
        ItemStack item = GuiUtils.createCustomHead(exchange ? HeadTextures.TAB_SELLER : HeadTextures.BANKER_ACCOUNT,
                lang().text(key), lore);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING,
                    exchange ? "tab-exchange" : "tab-deposit");
            if (open) meta.setEnchantmentGlintOverride(true);
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack depositInfoItem(LoveEconomy economy, int feePercent) {
        long hours = Math.max(1L, plugin.getConfig().getLong("banker.deposit.interval-hours", 12L));
        ItemStack item = GuiUtils.createCustomHead(HeadTextures.NPC_HEADER, lang().text("gui.banker.dep-info-title"),
                lang().lines("gui.banker.dep-info-lore", "hours", String.valueOf(hours),
                        "fee", String.valueOf(feePercent),
                        "max", CoinFormat.formatGlyphs(economy, plugin.getBankerManager().maxDeposit())));
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "info");
            item.setItemMeta(meta);
        }
        return item;
    }

    private void renderDepositTab(Inventory inv, LoveEconomy economy, Session session, int feePercent) {
        var bankers = plugin.getBankerManager();
        var deposit = bankers.settle(player.getUniqueId(), nowSeconds());
        inv.setItem(SLOT_INVEST, investItem(economy, session.deposited, feePercent, bankers.depositsReady()));
        inv.setItem(SLOT_STATUS, statusItem(economy, deposit));
        inv.setItem(SLOT_WITHDRAW, withdrawItem(deposit));
    }

    /** A button that cannot be used now: grey dye, "Name | Недоступно", reason and the blocked click (gui_gen 10.4). */
    private ItemStack disabledButton(String name, String reason, LoreBlocks.Hint blocked, String action) {
        List<String> lore = new ArrayList<>(LoreBlocks.blocked(lang().style(), "unavailable", reason, blocked));
        List<Component> lines = new ArrayList<>();
        for (String line : lore) lines.add(GuiUtils.line(player, line));
        ItemStack item = GuiUtils.createItem(Material.GRAY_DYE,
                GuiUtils.line(player, LoreBlocks.disabledName(lang().style(), name)), lines);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, action);
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack investItem(LoveEconomy economy, long onTable, int feePercent, boolean ready) {
        String name = lang().text("gui.banker.dep-invest");
        String plainName = name.contains("|") ? name.substring(0, name.indexOf('|')).replaceAll("<[^>]*>", "").trim() : name;
        boolean on = plugin.getBankerManager().depositsEnabled();
        if (!on || !ready || onTable <= 0) {
            return disabledButton(plainName,
                    lang().text(!on ? "gui.banker.dep-disabled" : ready ? "gui.banker.dep-invest-reason-empty"
                            : "gui.banker.dep-invest-reason-loading"),
                    LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.dep-invest-click")), "invest");
        }
        List<String> lore = new ArrayList<>(lang().lines("gui.banker.dep-invest-lore",
                "sum", CoinFormat.formatGlyphs(economy, onTable), "fee", String.valueOf(feePercent)));
        lore.addAll(LoreBlocks.clicks(lang().style(),
                LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.dep-invest-click"))));
        ItemStack item = GuiUtils.createCustomHead(HeadTextures.BANKER_DEPOSIT, name, lore);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "invest");
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack statusItem(LoveEconomy economy, dev.lovelace.loveshops.managers.BankerManager.Deposit d) {
        ItemStack item;
        if (d == null) {
            item = GuiUtils.createCustomHead(HeadTextures.WANDERER_INFO,
                    lang().text("gui.banker.dep-status", "state", lang().text("gui.banker.dep-status-state-none")),
                    lang().lines("gui.banker.dep-status-none-lore"));
        } else {
            var bankers = plugin.getBankerManager();
            long next = bankers.secondsToNextStep(d, nowSeconds());
            String nextText = next <= 0 ? lang().text("gui.banker.dep-next-now")
                    : lang().text("gui.banker.dep-next-in", "time", formatDuration(next));
            double driftPercent = (bankers.politenessOf(player.getUniqueId()) - bankers.neutralLevel())
                    * plugin.getConfig().getDouble("banker.deposit.politeness-drift-percent", 0.2);
            item = GuiUtils.createCustomHead(HeadTextures.WANDERER_INFO,
                    lang().text("gui.banker.dep-status", "state", lang().text("gui.banker.dep-status-state-open")),
                    lang().lines("gui.banker.dep-status-lore",
                            "balance", CoinFormat.formatGlyphs(economy, d.balance()),
                            "principal", CoinFormat.formatGlyphs(economy, d.principal()),
                            "result", resultText(d),
                            "next", nextText,
                            "drift", String.format(java.util.Locale.ROOT, "%+.1f", driftPercent)));
        }
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "status");
            item.setItemMeta(meta);
        }
        return item;
    }

    private String resultText(dev.lovelace.loveshops.managers.BankerManager.Deposit d) {
        if (d.principal() <= 0) return lang().text("gui.banker.dep-result-zero");
        double percent = (d.balance() - d.principal()) * 100.0 / d.principal();
        String shown = String.format(java.util.Locale.ROOT, "%.1f", Math.abs(percent));
        if (percent > 0.05) return lang().text("gui.banker.dep-result-plus", "percent", shown);
        if (percent < -0.05) return lang().text("gui.banker.dep-result-minus", "percent", shown);
        return lang().text("gui.banker.dep-result-zero");
    }

    private String formatDuration(long seconds) {
        long minutes = Math.max(1L, (seconds + 59) / 60);
        if (minutes < 60) return lang().text("gui.banker.dep-time-m", "m", String.valueOf(minutes));
        return lang().text("gui.banker.dep-time-hm", "h", String.valueOf(minutes / 60), "m", String.valueOf(minutes % 60));
    }

    private ItemStack withdrawItem(dev.lovelace.loveshops.managers.BankerManager.Deposit d) {
        String name = lang().text("gui.banker.dep-withdraw");
        String plainName = name.substring(0, name.indexOf('|')).replaceAll("<[^>]*>", "").trim();
        LoreBlocks.Hint hint = LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.dep-withdraw-click"));
        if (d == null) {
            return disabledButton(plainName, lang().text("gui.banker.dep-withdraw-reason-none"), hint, "withdraw");
        }
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        if (d.balance() > 0 && economy != null && !economy.canFit(player, d.balance())) {
            return disabledButton(plainName, lang().text("gui.banker.dep-withdraw-reason-room"), hint, "withdraw");
        }
        List<String> lore = new ArrayList<>(lang().lines("gui.banker.dep-withdraw-lore"));
        lore.addAll(LoreBlocks.clicks(lang().style(), hint));
        ItemStack item = GuiUtils.createCustomHead(HeadTextures.BANKER_WITHDRAW, name, lore);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "withdraw");
            item.setItemMeta(meta);
        }
        return item;
    }

    public static String getCoinName(Denomination den) {
        return CoinFormat.getCoinName(den);
    }

    public static String getCoinGlyph(Denomination den) {
        return CoinFormat.getCoinGlyph(den);
    }

    private static void initItemsAdder() {
        if (iaChecked) return;
        iaChecked = true;
        String[] candidates = {
                "dev.beer.itemsadder.api.CustomStack",
                "beer.devs.itemsadder.api.CustomStack",
                "dev.lone.itemsadder.api.CustomStack"
        };
        for (String candidate : candidates) {
            try {
                Class<?> customStackClass = Class.forName(candidate);
                iaGetInstance = customStackClass.getMethod("getInstance", String.class);
                iaGetItemStack = customStackClass.getMethod("getItemStack");
                if (iaGetInstance != null && iaGetItemStack != null) {
                    break;
                }
            } catch (Throwable ignored) {
                iaGetInstance = null;
                iaGetItemStack = null;
            }
        }
    }

    private static ItemStack getCustomStack(String id) {
        if (id == null || id.isBlank()) return null;
        ItemStack own = dev.lovelace.loveshops.utils.OwnContent.item(id);
        if (own != null) return own;
        initItemsAdder();
        if (iaGetInstance == null || iaGetItemStack == null) return null;
        try {
            Object customStack = iaGetInstance.invoke(null, id);
            if (customStack != null) {
                ItemStack is = (ItemStack) iaGetItemStack.invoke(customStack);
                if (is != null) return is.clone();
            }
        } catch (Throwable ignored) {
            // intentional: ItemsAdder is optional and its API may differ between versions
        }
        return null;
    }

    public static ItemStack getCoinItem(Denomination den) {
        if (den != null && den.itemId() != null && !den.itemId().isBlank()) {
            String id = den.itemId();
            ItemStack is = getCustomStack(id);
            if (is != null) return is;

            if (!id.contains(":")) {
                is = getCustomStack("voidcore:" + id);
                if (is != null) return is;
                is = getCustomStack("currency:" + id);
                if (is != null) return is;
            } else {
                String raw = id.substring(id.indexOf(':') + 1);
                is = getCustomStack(raw);
                if (is != null) return is;
            }
        }
        return new ItemStack(fallbackMaterial(den));
    }

    private static Material fallbackMaterial(Denomination den) {
        if (den != null && den.itemId() != null) {
            String id = den.itemId().toLowerCase();
            if (id.contains(":")) id = id.substring(id.indexOf(':') + 1);
            if (id.contains("netherite")) return Material.NETHERITE_INGOT;
            if (id.contains("diamond")) return Material.DIAMOND;
            if (id.contains("gold")) return Material.GOLD_INGOT;
            if (id.contains("iron")) return Material.IRON_INGOT;
            if (id.contains("copper")) return Material.COPPER_INGOT;

            Material mat = Material.matchMaterial(id);
            if (mat != null && !mat.isAir()) return mat;
        }
        long unit = den != null ? den.value() : 1;
        // unknown id: guess by value on the standard scale (1 / 100 / 2000 / 20000 / 100000)
        if (unit >= 100_000) return Material.NETHERITE_INGOT;
        if (unit >= 20_000) return Material.DIAMOND;
        if (unit >= 2_000) return Material.GOLD_INGOT;
        if (unit >= 100) return Material.IRON_INGOT;
        return Material.COPPER_INGOT;
    }

    private ItemStack optionButton(Denomination den, long maxCount, long unit, int feePercent, String currency) {
        ItemStack item = getCoinItem(den);
        item.setAmount((int) Math.min(64, Math.max(1, maxCount)));
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            String countSuffix = maxCount > 64 ? lang().text("gui.banker.option-suffix", "count", String.valueOf(maxCount)) : "";
            Component displayName;
            if (meta.hasDisplayName()) {
                displayName = countSuffix.isEmpty() ? meta.displayName() : meta.displayName().append(MessageUtils.parse(player, countSuffix));
            } else {
                displayName = MessageUtils.parse(player, getCoinName(den) + countSuffix);
            }
            meta.displayName(GuiUtils.noItalic(displayName));

            List<String> loreLines = new ArrayList<>(lang().lines("gui.banker.option-lore", "count", String.valueOf(maxCount)));
            if (feePercent > 0) loreLines.add(lang().text("gui.banker.option-fee", "fee", String.valueOf(feePercent)));
            loreLines.addAll(LoreBlocks.clicks(lang().style(),
                    LoreBlocks.hint(LoreBlocks.Click.LEFT, lang().text("gui.banker.option-click-one")),
                    LoreBlocks.hint(LoreBlocks.Click.SHIFT_LEFT, lang().text("gui.banker.option-click-max"))));
            List<Component> lore = new ArrayList<>();
            for (String line : loreLines) lore.add(GuiUtils.line(player, line));
            meta.lore(lore);

            meta.getPersistentDataContainer().set(denomKey(), PersistentDataType.LONG, unit);
            meta.getPersistentDataContainer().set(actionKey(), PersistentDataType.STRING, "option");
            item.setItemMeta(meta);
        }
        return item;
    }

    private NamespacedKey denomKey() { return dev.lovelace.loveshops.utils.Keys.of(plugin, DENOM_KEY); }
    private NamespacedKey actionKey() { return dev.lovelace.loveshops.utils.Keys.of(plugin, ACTION_KEY); }

    public static Session session(UUID uuid) { return SESSIONS.get(uuid); }
    public static void clearSession(UUID uuid) { SESSIONS.remove(uuid); }

    public static void toggleInfoMode(Player player) {
        Session session = SESSIONS.get(player.getUniqueId());
        if (session != null) {
            session.showExchangeRates = !session.showExchangeRates;
        }
    }

    /** The coin table's slot depends on the tab (see {@link #SLOT_DEPOSIT_TAB_TABLE}). */
    public static int tableSlot(Player player) {
        return tab(player) == Tab.DEPOSIT ? SLOT_DEPOSIT_TAB_TABLE : SLOT_DEPOSIT;
    }

    public static Tab tab(Player player) {
        Session session = SESSIONS.get(player.getUniqueId());
        return session == null ? Tab.EXCHANGE : session.tab;
    }

    public static void setTab(Player player, Tab tab) {
        Session session = SESSIONS.get(player.getUniqueId());
        if (session != null) session.tab = tab;
    }

    /** Rejected click on a button: bass note and the reason in chat (gui_gen 10.4). */
    private static void deny(LoveShops plugin, Player player, String langKey, String... kv) {
        player.playSound(player.getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_BASS, 0.7f, 0.8f);
        MessageUtils.event(player, plugin.getLangManager().text(langKey, kv));
    }

    /** Moves everything on the coin table into the deposit. Returns true when the table was emptied. */
    public static boolean invest(LoveShops plugin, Player player) {
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        Session session = SESSIONS.get(player.getUniqueId());
        if (economy == null || session == null || session.tab != Tab.DEPOSIT) return false;
        if (!session.lock.compareAndSet(false, true)) return false;
        try {
            var bankers = plugin.getBankerManager();
            if (session.deposited <= 0) {
                deny(plugin, player, "gui.banker.dep-invest-reason-empty");
                return false;
            }
            var result = bankers.invest(player.getUniqueId(), session.deposited, nowSeconds());
            switch (result.status()) {
                case OK -> {
                    session.deposited = 0;
                    session.maxInputUnit = 0;
                    session.minInputUnit = 0;
                    player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.1f);
                    MessageUtils.event(player, plugin.getLangManager().text("gui.banker.dep-invested",
                            "net", CoinFormat.formatGlyphs(economy, result.net()),
                            "fee", CoinFormat.formatGlyphs(economy, result.fee())));
                    return true;
                }
                case LIMIT -> deny(plugin, player, "gui.banker.dep-invest-limit",
                        "room", CoinFormat.formatGlyphs(economy, result.room()));
                case TOO_SMALL -> deny(plugin, player, "gui.banker.dep-invest-small",
                        "min", CoinFormat.formatGlyphs(economy, bankers.minDeposit()));
                case NOT_READY -> deny(plugin, player, "gui.banker.dep-not-ready");
                case DISABLED -> deny(plugin, player, "gui.banker.dep-disabled");
            }
            return false;
        } finally { session.lock.set(false); }
    }

    /** Pays the whole deposit out (the coins arrive a moment later, after the record is gone). */
    public static boolean withdrawDeposit(LoveShops plugin, Player player) {
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        Session session = SESSIONS.get(player.getUniqueId());
        if (economy == null || session == null || session.tab != Tab.DEPOSIT) return false;
        if (!session.lock.compareAndSet(false, true)) return false;
        try {
            switch (plugin.getBankerManager().withdraw(player, economy, nowSeconds())) {
                case OK -> {
                    return true;
                }
                case NONE -> deny(plugin, player, "gui.banker.deposit-none");
                case NO_ROOM -> deny(plugin, player, "gui.banker.deposit-no-room");
                case NOT_READY -> deny(plugin, player, "gui.banker.dep-not-ready");
            }
            return false;
        } finally { session.lock.set(false); }
    }

    public static long depositStack(LoveShops plugin, Player player, ItemStack stack) {
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        if (economy == null || stack == null || stack.getType().isAir()) return 0;
        long unit = economy.valueOf(stack);
        if (unit <= 0) return 0;
        int amount = stack.getAmount();
        if (amount <= 0 || unit > Long.MAX_VALUE / amount) return 0;
        long add = unit * (long) amount;
        if (add <= 0) return 0;
        Session session = SESSIONS.get(player.getUniqueId());
        if (session == null || session.inventory != player.getOpenInventory().getTopInventory()
                || !owns(session.inventory, player)) return 0;
        if (!session.lock.compareAndSet(false, true)) return 0;
        try {
            if (session.deposited > Long.MAX_VALUE - add) return 0;
            session.economy = economy;
            session.deposited += add;
            if (session.minInputUnit == 0 || unit < session.minInputUnit) {
                session.minInputUnit = unit;
            }
            if (unit > session.maxInputUnit) {
                session.maxInputUnit = unit;
            }
            return add;
        } finally { session.lock.set(false); }
    }

    public static boolean withdrawAll(LoveShops plugin, Player player) {
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        if (economy == null) return false;
        Session session = SESSIONS.get(player.getUniqueId());
        if (session == null || session.deposited <= 0) return false;
        if (!session.lock.compareAndSet(false, true)) return false;
        try {
            long value = session.deposited;
            session.deposited = 0;
            session.maxInputUnit = 0;
            session.minInputUnit = 0;
            if (value > 0) economy.give(player, value);
            return true;
        } finally { session.lock.set(false); }
    }

    public static boolean takeOption(LoveShops plugin, Player player, long unitValue, long count) {
        if (unitValue <= 0 || count <= 0) return false;
        LoveEconomy economy = plugin.getEconomy().orElse(null);
        if (economy == null) return false;
        Session session = SESSIONS.get(player.getUniqueId());
        if (session == null) return false;
        if (!session.lock.compareAndSet(false, true)) {
            MessageUtils.event(player, "<red>Подождите, операция ещё выполняется.</red>");
            return false;
        }
        try {
            if (session.deposited < unitValue) {
                MessageUtils.event(player, "<red>Недостаточно на столе.</red>");
                return false;
            }
            long maxCount = session.deposited / unitValue;
            count = Math.min(count, maxCount);
            if (count <= 0) return false;
            long need = unitValue * count;
            int feePercent = plugin.getBankerManager().getFeePercent(player.getUniqueId());
            long fee = feePercent > 0 ? (need * feePercent + 99) / 100 : 0;
            long totalCost = need + fee;

            long fromDeposit = Math.min(session.deposited, totalCost);
            long fromInventory = totalCost - fromDeposit;

            // Если средств на столе не хватает на оплату полной стоимости с комиссией
            if (fromInventory > 0) {
                // Если на столе не хватает даже на чистый номинал (need), уменьшаем count
                if (session.deposited < need) {
                    while (need + fee > session.deposited && count > 0) {
                        count--;
                        need = unitValue * count;
                        fee = feePercent > 0 ? (need * feePercent + 99) / 100 : 0;
                    }
                    if (count <= 0) {
                        MessageUtils.event(player, "<red>Не хватает с учётом комиссии.</red>");
                        return false;
                    }
                    totalCost = need + fee;
                    fromDeposit = Math.min(session.deposited, totalCost);
                    fromInventory = totalCost - fromDeposit;
                }
            }

            // Доплата комиссии из инвентаря игрока, если депозита на столе хватило на номинал, но не на сбор
            if (fromInventory > 0) {
                if (!economy.charge(player, fromInventory)) {
                    MessageUtils.event(player, "<red>Для операции требуется комиссия " + feePercent + "%: <yellow>" + fee + " " + economy.currencyName() + "</yellow> (не хватает " + fromInventory + ").</red>");
                    return false;
                }
            }

            session.deposited -= fromDeposit;
            if (session.deposited <= 0) {
                session.deposited = 0;
                session.maxInputUnit = 0;
                session.minInputUnit = 0;
            }

            // Выдаём номинал порциями не больше unitValue, чтобы LoveEconomy
            // не укрупняла монеты обратно в старший номинал при выдаче
            long remaining = need;
            while (remaining > 0) {
                long chunk = Math.min(remaining, unitValue);
                economy.give(player, chunk);
                remaining -= chunk;
            }

            // Убраны сообщения «Получено …» — игрок видит результат в GUI сам
            return true;
        } finally { session.lock.set(false); }
    }

    public static void onClose(LoveShops plugin, Player player, Inventory closed) {
        Session session = SESSIONS.get(player.getUniqueId());
        if (session == null || session.inventory != closed || !owns(closed, player)) return;
        onClose(plugin, player);
    }

    /** Quit/disable also settle the session, regardless of which view is currently open. */
    public static void onClose(LoveShops plugin, Player player) {
        Session session = SESSIONS.get(player.getUniqueId());
        if (session == null) return;
        LoveEconomy economy = plugin.getEconomy().orElse(session.economy);
        if (session.deposited > 0 && economy == null) {
            plugin.getLogger().severe("Cannot refund banker escrow for " + player.getUniqueId()
                    + ": economy unavailable; escrow retained");
            return;
        }
        if (!SESSIONS.remove(player.getUniqueId(), session)) return;
        long left = session.deposited;
        session.deposited = 0;
        session.inventory = null;
        if (left > 0) economy.give(player, left);
        if (plugin.isEnabled() && plugin.getNpcDialogueManager() != null)
            plugin.getNpcDialogueManager().sayBankerClose(player);
    }

    public static void shutdown(LoveShops plugin) {
        for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) onClose(plugin, player);
    }

    public static boolean isOptionSlot(int slot) {
        for (int s : OPTION_SLOTS) if (s == slot) return true;
        return false;
    }

    public static final class Session {
        private long deposited;
        private long maxInputUnit;
        private long minInputUnit;
        private boolean showExchangeRates;
        private Tab tab = Tab.EXCHANGE;
        private Inventory inventory;
        private LoveEconomy economy;
        private final AtomicBoolean lock = new AtomicBoolean(false);
    }
}
