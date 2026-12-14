package dev.lovelace.loveshops.managers;

import static org.junit.jupiter.api.Assertions.*;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class DepositMathTest {
    static final DepositMath.Params P = new DepositMath.Params(43_200, 14, 6.0, 0.2, 3, 3.0, 25.0, 3.0, 25.0, 2.0);

    @Test void nothingHappensBeforeAFullInterval() {
        var in = new DepositMath.State(1000, 1000, 0);
        var out = DepositMath.advance(in, 43_199, P, 3, new SplittableRandom(1));
        assertEquals(0, out.steps());
        assertSame(in, out.state());
    }

    @Test void longAbsenceIsCappedButConsumesAllElapsedTime() {
        var in = new DepositMath.State(1000, 1000, 0);
        long now = 43_200L * 100 + 5;
        var out = DepositMath.advance(in, now, P, 3, new SplittableRandom(7));
        assertEquals(14, out.steps());
        // All 100 intervals are written off, so the same absence cannot be replayed on the next open.
        assertEquals(43_200L * 100, out.state().lastStepAt());
        assertEquals(0, DepositMath.advance(out.state(), now, P, 3, new SplittableRandom(7)).steps());
    }

    @Test void sameSeedSameResult() {
        var in = new DepositMath.State(5000, 5000, 0);
        var a = DepositMath.advance(in, 43_200L * 10, P, 3, new SplittableRandom(42));
        var b = DepositMath.advance(in, 43_200L * 10, P, 3, new SplittableRandom(42));
        assertEquals(a, b);
    }

    @Test void balanceStaysInsideZeroAndCap() {
        var rng = new SplittableRandom(3);
        long balance = 1000;
        for (int i = 0; i < 100_000; i++) {
            balance = DepositMath.step(balance, 1000, P, 6, rng);
            assertTrue(balance >= 0 && balance <= 2000, "balance " + balance);
        }
    }

    @Test void zeroBalanceStaysZero() {
        assertEquals(0, DepositMath.step(0, 1000, P, 6, new SplittableRandom(1)));
    }

    @Test void neutralPlayerHasNoEdgeButPoliteOnesDo() {
        // No jackpots/crashes and no cap, so the mean of one step is exactly the drift.
        var plain = new DepositMath.Params(60, 1, 6.0, 0.2, 3, 0, 0, 0, 0, 1000.0);
        double neutral = meanStep(plain, 3);
        double polite = meanStep(plain, 6);
        double rude = meanStep(plain, 1);
        assertEquals(0.0, neutral, 0.25);
        assertTrue(polite > neutral + 0.3, "polite " + polite + " neutral " + neutral);
        assertTrue(rude < neutral - 0.2, "rude " + rude + " neutral " + neutral);
    }

    private static double meanStep(DepositMath.Params p, int level) {
        var rng = new SplittableRandom(99);
        double sum = 0;
        int n = 200_000;
        for (int i = 0; i < n; i++) sum += (DepositMath.step(1_000_000, 1_000_000, p, level, rng) - 1_000_000) / 10_000.0;
        return sum / n;
    }

    @Test void feeRoundsUpAndNeverExceedsAmount() {
        assertEquals(0, DepositMath.fee(100, 0));
        assertEquals(7, DepositMath.fee(100, 7));
        assertEquals(1, DepositMath.fee(1, 7));
        assertEquals(15, DepositMath.fee(15, 100));
        assertEquals(0, DepositMath.fee(0, 7));
    }

    @Test void paramsAreClampedToSaneRanges() {
        var p = new DepositMath.Params(1, 0, 500, 99, 3, 99, 9999, 99, 9999, 0.1);
        assertEquals(60, p.intervalSeconds());
        assertEquals(1, p.maxCatchUpSteps());
        assertEquals(90.0, p.volatilityPercent());
        assertEquals(5.0, p.politenessDriftPercent());
        assertEquals(50.0, p.jackpotChancePercent());
        assertEquals(95.0, p.crashPercent());
        assertEquals(1.0, p.maxMultiplier());
    }
}
