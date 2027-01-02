package dev.lovelace.loveshops.models;

import java.util.List;
import java.util.Optional;
import java.util.Random;

/**
 * The ExecutableItems potions that had no source. Like {@link DaggerBooks} they are added in code: a server's
 * existing pool and crate tables are never extended by an update.
 */
public record EiPotions(String item, String name) {
    public static List<EiPotions> all() {
        return List.of(
                new EiPotions("voidcore_magnet_potion", "<aqua>Зелье магнитного притяжения</aqua>"),
                new EiPotions("voidcore_attack_speed_potion", "<yellow>Зелье ускорения атаки</yellow>"),
                new EiPotions("voidcore_vampire_potion", "<dark_red>Зелье вампиризма</dark_red>"));
    }

    /** With {@code chancePercent}, one of the potions. */
    public static Optional<EiPotions> bonus(double chancePercent, Random random) {
        if (random.nextDouble() * 100.0 >= chancePercent) return Optional.empty();
        var potions = all();
        return Optional.of(potions.get(random.nextInt(potions.size())));
    }

    /** Pool id, also the key for a price override in prices.yml (wanderer). */
    public String id() {
        return "potion_" + item;
    }

    public String externalId() {
        return "executableitems:" + item;
    }
}
