package dev.lovelace.loveshops.utils;

import dev.lovelace.lovecore.api.LoveCore;
import dev.lovelace.lovecore.api.economy.TaxOracle;

import java.util.UUID;

/** Reputation tax on NPC purchases. Use the same result for the shown price, the charge and the refund. */
public final class NpcTax {
    private NpcTax() {
    }

    public static long apply(UUID playerId, long price) {
        if (price <= 0) return price;
        return LoveCore.service(TaxOracle.class).map(oracle -> oracle.applyToCost(playerId, price)).orElse(price);
    }

    public static int apply(UUID playerId, int price) {
        return (int) Math.min(Integer.MAX_VALUE, apply(playerId, (long) price));
    }
}
