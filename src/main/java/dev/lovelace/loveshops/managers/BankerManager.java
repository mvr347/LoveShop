package dev.lovelace.loveshops.managers;

import dev.lovelace.lovecore.api.LoveCore;
import dev.lovelace.lovecore.api.economy.LoveEconomy;
import dev.lovelace.lovecore.api.social.BehaviorLevels;
import dev.lovelace.loveshops.LoveShops;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;

/**
 * Комиссия банкира: базовая из config ({@code banker.fee-percent}), плюс персональные
 * оверрайды в таблице {@code banker_fee_overrides}.
 */
public class BankerManager {

    private final LoveShops plugin;
    /** Кэш: uuid → fee %. Отсутствие ключа = использовать базовую из конфига. */
    private final Map<UUID, Integer> feeOverrides = new ConcurrentHashMap<>();

    /** One player's risky deposit (smallest coin unit; times in epoch seconds). */
    public record Deposit(long principal, long balance, long lastStepAt, long openedAt) {
        DepositMath.State state() {
            return new DepositMath.State(principal, balance, lastStepAt);
        }
    }

    /** Outcome of {@link #invest}. */
    public enum InvestStatus { OK, NOT_READY, DISABLED, TOO_SMALL, LIMIT }

    public record InvestResult(InvestStatus status, long net, long fee, long room) {
    }

    /** Outcome of {@link #withdraw}. */
    public enum WithdrawStatus { OK, NONE, NOT_READY, NO_ROOM }

    /**
     * Deposits by player. Mutated on the main thread only; the async loader fills it once at start. The cache is
     * the truth for the game, the table is written behind it through the single ordered DB thread.
     */
    private final Map<UUID, Deposit> deposits = new ConcurrentHashMap<>();
    private volatile boolean depositsLoaded;
    /**
     * Players whose whole deposit is between "record removed" and "coins given". Investing is refused meanwhile: if the
     * payout then has to restore the record (player left, no room), a fresh deposit opened in that gap would be
     * overwritten and its coins lost.
     */
    private final java.util.Set<UUID> paying = ConcurrentHashMap.newKeySet();
    private final RandomGenerator random = RandomGenerator.getDefault();

    public BankerManager(LoveShops plugin) {
        this.plugin = plugin;
        loadAll();
        loadDeposits();
    }

    // ---------- risky deposit ----------

    public boolean depositsEnabled() {
        return plugin.getConfig().getBoolean("banker.deposit.enabled", true);
    }

    public boolean depositsReady() {
        return depositsLoaded;
    }

    /** Biggest sum one player may keep in the deposit (principal side, smallest coin unit). */
    public long maxDeposit() {
        return Math.max(1L, plugin.getConfig().getLong("banker.deposit.max-amount", 20_000L));
    }

    public long minDeposit() {
        return Math.max(1L, plugin.getConfig().getLong("banker.deposit.min-amount", 100L));
    }

    DepositMath.Params params() {
        var c = plugin.getConfig();
        return new DepositMath.Params(
                Math.max(1L, c.getLong("banker.deposit.interval-hours", 12L)) * 3600L,
                c.getInt("banker.deposit.max-catch-up-steps", 14),
                c.getDouble("banker.deposit.volatility-percent", 6.0),
                c.getDouble("banker.deposit.politeness-drift-percent", 0.2),
                neutralLevel(),
                c.getDouble("banker.deposit.jackpot-chance-percent", 3.0),
                c.getDouble("banker.deposit.jackpot-percent", 25.0),
                c.getDouble("banker.deposit.crash-chance-percent", 3.0),
                c.getDouble("banker.deposit.crash-percent", 25.0),
                c.getDouble("banker.deposit.max-multiplier", 2.0));
    }

    public int neutralLevel() {
        return LoveCore.service(BehaviorLevels.class).map(BehaviorLevels::neutralLevel).orElse(3);
    }

    /**
     * The deposit tab stays reachable for a player who still HAS a deposit even when new deposits are switched off:
     * turning the feature off must never trap their coins.
     */
    public boolean tabsVisible(UUID playerId) {
        return depositsEnabled() || deposits.containsKey(playerId) || paying.contains(playerId);
    }

    /** Politeness step of the player, neutral when LoveBehavior is absent (no data is no drift). */
    public int politenessOf(UUID playerId) {
        return LoveCore.service(BehaviorLevels.class)
                .map(levels -> Math.max(0, Math.min(BehaviorLevels.MAX_LEVEL, levels.politenessLevel(playerId))))
                .orElse(neutralLevel());
    }

    public Deposit deposit(UUID playerId) {
        return deposits.get(playerId);
    }

    /** Seconds until the next step of this deposit (0 when one is already due). */
    public long secondsToNextStep(Deposit d, long nowSeconds) {
        return Math.max(0L, d.lastStepAt() + params().intervalSeconds() - nowSeconds);
    }

    /**
     * Plays the steps that are due and persists the result. Called before ANY read that shows or pays the balance, so a
     * loss cannot be dodged by withdrawing first and a result cannot be re-rolled by reopening the menu.
     */
    public Deposit settle(UUID playerId, long nowSeconds) {
        return deposits.computeIfPresent(playerId, (id, d) -> {
            DepositMath.Advance adv = DepositMath.advance(d.state(), nowSeconds, params(), politenessOf(id), random);
            if (adv.state().equals(d.state())) return d;
            Deposit next = new Deposit(d.principal(), adv.state().balance(), adv.state().lastStepAt(), d.openedAt());
            persist(id, next);
            return next;
        });
    }

    /**
     * Puts {@code gross} coins into the deposit. The fee is cut from them first (rounded up, same fee as the exchange,
     * personal override included). The caller has ALREADY taken the coins off the player's table; on any status but
     * {@code OK} nothing changed and the coins must stay on the table.
     */
    public InvestResult invest(UUID playerId, long gross, long nowSeconds) {
        if (!depositsEnabled()) return new InvestResult(InvestStatus.DISABLED, 0, 0, 0);
        if (!depositsLoaded || paying.contains(playerId)) return new InvestResult(InvestStatus.NOT_READY, 0, 0, 0);
        if (gross < minDeposit()) return new InvestResult(InvestStatus.TOO_SMALL, 0, 0, 0);
        long fee = DepositMath.fee(gross, getFeePercent(playerId));
        long net = gross - fee;
        if (net <= 0) return new InvestResult(InvestStatus.TOO_SMALL, 0, 0, 0);
        settle(playerId, nowSeconds);
        Deposit cur = deposits.get(playerId);
        long held = cur == null ? 0 : cur.principal();
        long room = Math.max(0L, maxDeposit() - held);
        if (net > room) return new InvestResult(InvestStatus.LIMIT, 0, 0, room);
        Deposit next = cur == null
                ? new Deposit(net, net, nowSeconds, nowSeconds)
                : new Deposit(cur.principal() + net, cur.balance() + net, cur.lastStepAt(), cur.openedAt());
        deposits.put(playerId, next);
        persist(playerId, next);
        return new InvestResult(InvestStatus.OK, net, fee, room - net);
    }

    /**
     * Pays the whole balance out. Order is "remove the record, then pay": the row is deleted on the ordered DB
     * thread FIRST and the coins are given after it, so a crash in between loses the payout instead of paying twice
     * (a restart would otherwise find the row still there). If the player left or has no room by then the record is
     * restored.
     */
    public WithdrawStatus withdraw(Player player, LoveEconomy economy, long nowSeconds) {
        if (!depositsLoaded) return WithdrawStatus.NOT_READY;
        UUID id = player.getUniqueId();
        Deposit d = settle(id, nowSeconds);
        if (d == null) return WithdrawStatus.NONE;
        if (d.balance() > 0 && !economy.canFit(player, d.balance())) return WithdrawStatus.NO_ROOM;
        if (!deposits.remove(id, d)) return WithdrawStatus.NONE;
        paying.add(id);
        plugin.getDatabaseManager().runAsync(() -> {
            deleteRow(id);
            try {
                Bukkit.getScheduler().runTask(plugin, () -> payOut(player, economy, d));
            } catch (RuntimeException disabling) {
                // Plugin is shutting down: the payout cannot run, put the record back so nothing is lost.
                plugin.getLogger().severe("Banker payout of " + d.balance() + " for " + id
                        + " could not be scheduled, restoring the deposit: " + disabling.getMessage());
                restoreRow(id, d);
            }
        });
        return WithdrawStatus.OK;
    }

    private void payOut(Player player, LoveEconomy economy, Deposit d) {
        UUID id = player.getUniqueId();
        if (d.balance() > 0 && (!player.isOnline() || !economy.canFit(player, d.balance()))) {
            // Gone or full between the click and the payout: the deposit comes back as it was.
            deposits.putIfAbsent(id, d);
            persist(id, deposits.get(id));
            paying.remove(id);
            return;
        }
        paying.remove(id);
        if (d.balance() > 0) economy.give(player, d.balance());
        if (plugin.getNpcDialogueManager() != null) plugin.getNpcDialogueManager().sayBankerClose(player);
        dev.lovelace.loveshops.utils.MessageUtils.event(player, plugin.getLangManager().text(
                "gui.banker.deposit-paid", "amount", dev.lovelace.loveshops.utils.CoinFormat.formatGlyphs(economy, d.balance())));
    }

    private void restoreRow(UUID id, Deposit d) {
        deposits.putIfAbsent(id, d);
        upsertRow(id, deposits.get(id));
        paying.remove(id);
    }

    private void persist(UUID id, Deposit d) {
        plugin.getDatabaseManager().runAsync(() -> upsertRow(id, d));
    }

    private void upsertRow(UUID id, Deposit d) {
        try (Connection conn = plugin.getDatabaseManager().getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                 INSERT INTO banker_deposits (player_uuid, principal, balance, last_step_at, opened_at)
                 VALUES (?, ?, ?, ?, ?)
                 ON CONFLICT(player_uuid) DO UPDATE SET
                     principal = EXCLUDED.principal, balance = EXCLUDED.balance,
                     last_step_at = EXCLUDED.last_step_at
                 """)) {
            ps.setString(1, id.toString());
            ps.setLong(2, d.principal());
            ps.setLong(3, d.balance());
            ps.setLong(4, d.lastStepAt());
            ps.setLong(5, d.openedAt());
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().severe("Ошибка записи вклада банкира " + id + ": " + e.getMessage());
        }
    }

    private void deleteRow(UUID id) {
        try (Connection conn = plugin.getDatabaseManager().getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM banker_deposits WHERE player_uuid = ?")) {
            ps.setString(1, id.toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().severe("Ошибка удаления вклада банкира " + id + ": " + e.getMessage());
        }
    }

    private void loadDeposits() {
        plugin.getDatabaseManager().runAsync(() -> {
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                     "SELECT player_uuid, principal, balance, last_step_at, opened_at FROM banker_deposits");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        deposits.putIfAbsent(UUID.fromString(rs.getString("player_uuid")), new Deposit(
                                rs.getLong("principal"), rs.getLong("balance"),
                                rs.getLong("last_step_at"), rs.getLong("opened_at")));
                    } catch (IllegalArgumentException e) {
                        plugin.getLogger().warning("Банкир: пропущен вклад с неверным UUID: " + e.getMessage());
                    }
                }
                depositsLoaded = true;
            } catch (SQLException e) {
                // Stay not-ready: investing over an unread table could overwrite a real deposit.
                plugin.getLogger().severe("Не удалось загрузить вклады банкира, вклады отключены: " + e.getMessage());
            }
        });
    }

    public int getBaseFeePercent() {
        return Math.max(0, Math.min(100, plugin.getConfig().getInt("banker.fee-percent", 7)));
    }

    /**
     * Эффективная комиссия игрока: персональная, если задана, иначе базовая.
     */
    public int getFeePercent(UUID playerUuid) {
        if (playerUuid == null) return getBaseFeePercent();
        Integer override = feeOverrides.get(playerUuid);
        return override != null ? override : getBaseFeePercent();
    }

    public boolean hasOverride(UUID playerUuid) {
        return playerUuid != null && feeOverrides.containsKey(playerUuid);
    }

    /**
     * Установить персональную комиссию (0–100). Пишет в БД и кэш.
     */
    public CompletableFuture<Void> setFeePercent(UUID playerUuid, int feePercent, String setBy) {
        int clamped = Math.max(0, Math.min(100, feePercent));
        feeOverrides.put(playerUuid, clamped);
        CompletableFuture<Void> future = new CompletableFuture<>();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            String sql = """
                INSERT INTO banker_fee_overrides (player_uuid, fee_percent, set_by)
                VALUES (?, ?, ?)
                ON CONFLICT(player_uuid) DO UPDATE SET
                    fee_percent = EXCLUDED.fee_percent,
                    set_by = EXCLUDED.set_by,
                    set_at = strftime('%s', 'now')
                """;
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUuid.toString());
                ps.setInt(2, clamped);
                ps.setString(3, setBy != null ? setBy : "console");
                ps.executeUpdate();
                future.complete(null);
            } catch (SQLException e) {
                plugin.getLogger().severe("Ошибка записи комиссии банкира: " + e.getMessage());
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    /**
     * Сбросить персональную комиссию → снова базовая.
     */
    public CompletableFuture<Void> clearFeePercent(UUID playerUuid) {
        feeOverrides.remove(playerUuid);
        CompletableFuture<Void> future = new CompletableFuture<>();
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                     "DELETE FROM banker_fee_overrides WHERE player_uuid = ?")) {
                ps.setString(1, playerUuid.toString());
                ps.executeUpdate();
                future.complete(null);
            } catch (SQLException e) {
                plugin.getLogger().severe("Ошибка сброса комиссии банкира: " + e.getMessage());
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    private void loadAll() {
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            try (Connection conn = plugin.getDatabaseManager().getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                     "SELECT player_uuid, fee_percent FROM banker_fee_overrides");
                 ResultSet rs = ps.executeQuery()) {
                int n = 0;
                while (rs.next()) {
                    try {
                        UUID uuid = UUID.fromString(rs.getString("player_uuid"));
                        int fee = Math.max(0, Math.min(100, rs.getInt("fee_percent")));
                        feeOverrides.put(uuid, fee);
                        n++;
                    } catch (IllegalArgumentException e) {
                        plugin.getLogger().warning("Банкир: пропущена строка комиссии с неверным UUID: " + e.getMessage());
                    }
                }
                if (n > 0) {
                    plugin.getLogger().info("Загружено персональных комиссий банкира: " + n);
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("Не удалось загрузить комиссии банкира: " + e.getMessage());
            }
        });
    }
}
