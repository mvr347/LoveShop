package dev.lovelace.loveshops.managers;

import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;

/**
 * Weighted loot selection for caravan crates. The old table picked an entry uniformly and then rolled its {@code chance}, so
 * every new entry diluted all the others. Now an entry is picked by {@code weight}; {@code chance} stays as the acceptance
 * roll of the picked entry (a rare drop simply has chance 100 and a small weight). Rarity tiers give a weight when the
 * config does not state one and decide how the crate quality (good / bad) shifts the odds: it scales only rare and epic
 * weights, so a good crate finds more of the rare things without changing the bulk.
 *
 * <p>Pure: no Bukkit server needed, the random source is passed in (seeded in tests).</p>
 */
public final class LootSelector {

    public enum Rarity {
        COMMON, RARE, EPIC;

        public static Rarity parse(String raw, Rarity fallback) {
            if (raw == null) return fallback;
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return fallback;
            }
        }
    }

    /** Default weights per rarity when an entry gives none ({@code caravan.lost.rarity-weights}). */
    public record RarityWeights(double common, double rare, double epic) {
        public static final RarityWeights DEFAULT = new RarityWeights(100.0, 8.0, 2.0);

        public double of(Rarity rarity) {
            return switch (rarity) {
                case COMMON -> common;
                case RARE -> rare;
                case EPIC -> epic;
            };
        }

        public static RarityWeights fromConfig(ConfigurationSection section) {
            if (section == null) return DEFAULT;
            return new RarityWeights(
                    Math.max(0.0, section.getDouble("common", DEFAULT.common)),
                    Math.max(0.0, section.getDouble("rare", DEFAULT.rare)),
                    Math.max(0.0, section.getDouble("epic", DEFAULT.epic)));
        }
    }

    /** One line of a crate table. {@code chance} is the acceptance percent of a picked entry (0-100). */
    public record Entry(String itemId, double weight, double chance, int min, int max, Rarity rarity) {
    }

    /** What a roll produced. */
    public record Drop(Entry entry, int count) {
    }

    private LootSelector() {
    }

    /**
     * Reads one entry. An entry that states neither {@code weight} nor {@code rarity} is a legacy one: it weighs like
     * a common entry and keeps the old default chance of 50. A new-style entry accepts at 100 unless told otherwise,
     * because its odds are already in the weight.
     */
    public static Entry parseEntry(ConfigurationSection section, String defaultItem, RarityWeights weights) {
        String item = section.getString("material", section.getString("itemsadder", section.getString("item", defaultItem)));
        boolean newStyle = section.contains("weight") || section.contains("rarity");
        Rarity rarity = Rarity.parse(section.getString("rarity"), Rarity.COMMON);
        double weight = section.contains("weight") ? Math.max(0.0, section.getDouble("weight")) : weights.of(rarity);
        double chance = section.getDouble("chance", newStyle ? 100.0 : 50.0);
        int min = Math.max(1, section.getInt("min", 1));
        int max = Math.max(min, section.getInt("max", min));
        return new Entry(item, weight, chance, min, max, rarity);
    }

    /** Weight of an entry in a crate whose quality scales the odds by {@code qualityMultiplier}. */
    public static double effectiveWeight(Entry entry, double qualityMultiplier) {
        double w = Math.max(0.0, entry.weight());
        return entry.rarity() == Rarity.COMMON ? w : w * Math.max(0.0, qualityMultiplier);
    }

    /** Picks an entry by weight; {@code roll} is uniform in [0, 1). Empty when the table has no weight at all. */
    public static Optional<Entry> pick(List<Entry> table, double qualityMultiplier, double roll) {
        double total = 0.0;
        for (Entry e : table) total += effectiveWeight(e, qualityMultiplier);
        if (total <= 0.0) return Optional.empty();
        double target = roll * total;
        double acc = 0.0;
        Entry last = null;
        for (Entry e : table) {
            double w = effectiveWeight(e, qualityMultiplier);
            if (w <= 0.0) continue;
            last = e;
            acc += w;
            if (target < acc) return Optional.of(e);
        }
        return Optional.ofNullable(last);
    }

    /**
     * One roll of a crate: pick by weight, then the acceptance chance (scaled by the quality multiplier like before),
     * then an amount in [min, max] shifted by the quality ("bad" halves the spread upwards, "good" starts from the middle).
     */
    public static Optional<Drop> roll(List<Entry> table, String quality, double chanceMultiplier, Random random) {
        Optional<Entry> picked = pick(table, chanceMultiplier, random.nextDouble());
        if (picked.isEmpty()) return Optional.empty();
        Entry entry = picked.get();
        double acceptance = random.nextDouble() * 100.0;
        if (acceptance > entry.chance() * chanceMultiplier) return Optional.empty();
        int min = entry.min();
        int max = entry.max();
        if ("bad".equals(quality)) max = Math.max(min, min + (max - min) / 2);
        if ("good".equals(quality)) min = Math.max(min, (min + max) / 2);
        int count = min >= max ? min : min + random.nextInt(max - min + 1);
        return Optional.of(new Drop(entry, count));
    }

    /** Chat colour tag of a rarity for the reward line. */
    public static String colorTag(Rarity rarity) {
        return switch (rarity) {
            case COMMON -> "green";
            case RARE -> "aqua";
            case EPIC -> "light_purple";
        };
    }

    public static List<Entry> parseTable(ConfigurationSection section, String defaultItem, RarityWeights weights) {
        List<Entry> table = new ArrayList<>();
        if (section == null) return table;
        for (String key : section.getKeys(false)) {
            ConfigurationSection itemSec = section.getConfigurationSection(key);
            if (itemSec != null) table.add(parseEntry(itemSec, defaultItem, weights));
        }
        return table;
    }
}
