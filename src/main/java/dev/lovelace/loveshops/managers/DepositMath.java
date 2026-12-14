package dev.lovelace.loveshops.managers;

import java.util.random.RandomGenerator;

/**
 * Pure maths of the banker's risky deposit (no Bukkit, no clock, no global random: everything is injected so the
 * result is reproducible in a test).
 *
 * <p>A deposit moves in steps. Each step multiplies the balance by {@code 1 + r}, where {@code r} is uniform in
 * {@code [-volatility, +volatility]} plus a small drift that depends on the player's politeness, and with a small
 * chance the step is a jackpot or a crash instead. The balance never leaves {@code [0, principal * maxMultiplier]}.
 */
public final class DepositMath {

    private DepositMath() {
    }

    /** Tunables, all in percent unless stated otherwise. */
    public record Params(long intervalSeconds, int maxCatchUpSteps, double volatilityPercent,
                         double politenessDriftPercent, int neutralLevel,
                         double jackpotChancePercent, double jackpotPercent,
                         double crashChancePercent, double crashPercent, double maxMultiplier) {
        public Params {
            if (intervalSeconds < 60) intervalSeconds = 60;
            if (maxCatchUpSteps < 1) maxCatchUpSteps = 1;
            volatilityPercent = Math.max(0.0, Math.min(90.0, volatilityPercent));
            politenessDriftPercent = Math.max(0.0, Math.min(5.0, politenessDriftPercent));
            jackpotChancePercent = Math.max(0.0, Math.min(50.0, jackpotChancePercent));
            crashChancePercent = Math.max(0.0, Math.min(50.0, crashChancePercent));
            jackpotPercent = Math.max(0.0, Math.min(200.0, jackpotPercent));
            crashPercent = Math.max(0.0, Math.min(95.0, crashPercent));
            if (maxMultiplier < 1.0) maxMultiplier = 1.0;
        }
    }

    /** What a deposit holds: balance and principal in the smallest coin unit, last step in epoch seconds. */
    public record State(long principal, long balance, long lastStepAt) {
    }

    /** Result of {@link #advance}: the new state and how many steps were really played. */
    public record Advance(State state, int steps) {
    }

    /**
     * Plays every full interval that has elapsed since the last step (at most {@code maxCatchUpSteps} of them) and moves
     * {@code lastStepAt} over ALL elapsed intervals, so a long absence cannot be replayed later or re-rolled by reopening.
     */
    public static Advance advance(State in, long nowSeconds, Params p, int politenessLevel, RandomGenerator rng) {
        long elapsed = nowSeconds - in.lastStepAt();
        if (elapsed < p.intervalSeconds()) return new Advance(in, 0);
        long due = elapsed / p.intervalSeconds();
        int steps = (int) Math.min(due, p.maxCatchUpSteps());
        long balance = in.balance();
        for (int i = 0; i < steps; i++) {
            balance = step(balance, in.principal(), p, politenessLevel, rng);
        }
        long last = in.lastStepAt() + due * p.intervalSeconds();
        return new Advance(new State(in.principal(), balance, last), steps);
    }

    /** One step. Result is rounded down: the rounding always favours the bank, on gains and on losses alike. */
    static long step(long balance, long principal, Params p, int politenessLevel, RandomGenerator rng) {
        if (balance <= 0) return 0;
        double roll = rng.nextDouble() * 100.0;
        double change;
        if (roll < p.jackpotChancePercent()) {
            change = p.jackpotPercent();
        } else if (roll < p.jackpotChancePercent() + p.crashChancePercent()) {
            change = -p.crashPercent();
        } else {
            double drift = (politenessLevel - p.neutralLevel()) * p.politenessDriftPercent();
            change = (rng.nextDouble() * 2.0 - 1.0) * p.volatilityPercent() + drift;
        }
        double factor = Math.max(0.0, 1.0 + change / 100.0);
        long next = (long) Math.floor(balance * factor);
        long cap = (long) Math.floor(principal * p.maxMultiplier());
        return Math.max(0L, Math.min(next, cap));
    }

    /** Fee charged on a deposit, rounded up (in favour of the bank), never more than the amount itself. */
    public static long fee(long amount, int feePercent) {
        if (amount <= 0 || feePercent <= 0) return 0;
        long fee = (amount * feePercent + 99) / 100;
        return Math.min(fee, amount);
    }
}
