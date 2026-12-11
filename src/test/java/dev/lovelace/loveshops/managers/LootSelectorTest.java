package dev.lovelace.loveshops.managers;

import dev.lovelace.loveshops.managers.LootSelector.Entry;
import dev.lovelace.loveshops.managers.LootSelector.Rarity;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LootSelectorTest {
    private static Entry common(String id, double weight) {
        return new Entry(id, weight, 100, 1, 1, Rarity.COMMON);
    }

    private static Entry rare(String id, double weight) {
        return new Entry(id, weight, 100, 1, 1, Rarity.RARE);
    }

    private static Map<String, Integer> sample(List<Entry> table, double mul, int n, long seed) {
        Random random = new Random(seed);
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < n; i++) {
            LootSelector.pick(table, mul, random.nextDouble()).ifPresent(e -> counts.merge(e.itemId(), 1, Integer::sum));
        }
        return counts;
    }

    @Test
    void pickFollowsTheWeights() {
        List<Entry> table = List.of(common("a", 100), common("b", 300));
        Map<String, Integer> counts = sample(table, 1.0, 40_000, 7);
        double shareA = counts.get("a") / 40_000.0;
        assertEquals(0.25, shareA, 0.02);
    }

    @Test
    void addingARareEntryDoesNotChangeTheRatioOfTheOthers() {
        List<Entry> before = List.of(common("iron", 100), common("gold", 100));
        List<Entry> after = new ArrayList<>(before);
        after.add(rare("potion", 8));
        Map<String, Integer> b = sample(before, 1.0, 60_000, 11);
        Map<String, Integer> a = sample(after, 1.0, 60_000, 11);
        double ratioBefore = (double) b.get("iron") / b.get("gold");
        double ratioAfter = (double) a.get("iron") / a.get("gold");
        assertEquals(ratioBefore, ratioAfter, 0.08, "the bulk keeps its proportions");
        assertEquals(8.0 / 208.0, a.get("potion") / 60_000.0, 0.006);
    }

    @Test
    void theOldUniformPickDilutedEveryoneThisDoesNot() {
        // Legacy shape: N equal entries -> each 1/N. A rare of weight 8 next to 3 commons of 100 takes ~2.6 %, not 25 %.
        List<Entry> table = List.of(common("a", 100), common("b", 100), common("c", 100), rare("r", 8));
        double share = sample(table, 1.0, 50_000, 3).get("r") / 50_000.0;
        assertTrue(share < 0.04, "rare share " + share);
    }

    @Test
    void qualityShiftsOnlyRareAndEpicWeights() {
        Entry iron = common("iron", 100);
        Entry potion = rare("potion", 10);
        assertEquals(100.0, LootSelector.effectiveWeight(iron, 1.25));
        assertEquals(12.5, LootSelector.effectiveWeight(potion, 1.25));
        assertEquals(5.5, LootSelector.effectiveWeight(potion, 0.55), 1e-9);
        double good = sample(List.of(iron, potion), 1.25, 60_000, 5).get("potion") / 60_000.0;
        double bad = sample(List.of(iron, potion), 0.55, 60_000, 5).get("potion") / 60_000.0;
        assertTrue(good > bad * 1.8, "good " + good + " bad " + bad);
    }

    @Test
    void sameSeedSameDropsAndAcceptanceUsesChance() {
        List<Entry> table = List.of(new Entry("a", 1, 50, 2, 6, Rarity.COMMON), common("b", 1));
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();
        for (List<String> out : List.of(first, second)) {
            Random r = new Random(99);
            for (int i = 0; i < 50; i++) {
                LootSelector.roll(table, "normal", 1.0, r).ifPresentOrElse(
                        d -> out.add(d.entry().itemId() + d.count()), () -> out.add("-"));
            }
        }
        assertEquals(first, second);
        // "a" accepts only half the time and always lands in 2..6 after being accepted
        Random r = new Random(1);
        int accepted = 0;
        int picked = 0;
        for (int i = 0; i < 20_000; i++) {
            var d = LootSelector.roll(List.of(table.get(0)), "normal", 1.0, r);
            picked++;
            if (d.isPresent()) {
                accepted++;
                assertTrue(d.get().count() >= 2 && d.get().count() <= 6);
            }
        }
        assertEquals(0.5, accepted / (double) picked, 0.02);
    }

    @Test
    void badQualityHalvesTheUpperSpreadAndGoodStartsFromTheMiddle() {
        List<Entry> table = List.of(new Entry("a", 1, 100, 10, 30, Rarity.COMMON));
        Random r = new Random(4);
        for (int i = 0; i < 500; i++) {
            int bad = LootSelector.roll(table, "bad", 1.0, r).orElseThrow().count();
            int good = LootSelector.roll(table, "good", 1.0, r).orElseThrow().count();
            assertTrue(bad >= 10 && bad <= 20, "bad " + bad);
            assertTrue(good >= 20 && good <= 30, "good " + good);
        }
    }

    @Test
    void emptyOrZeroWeightTableGivesNothing() {
        assertTrue(LootSelector.pick(List.of(), 1.0, 0.5).isEmpty());
        assertTrue(LootSelector.pick(List.of(common("a", 0)), 1.0, 0.5).isEmpty());
        assertTrue(LootSelector.roll(List.of(), "normal", 1.0, new Random(1)).isEmpty());
    }

    @Test
    void legacyEntriesWithoutWeightKeepTheOldMeaning() {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new java.io.StringReader(
                "old:\n  material: GOLD_INGOT\n  chance: 70\n  min: 12\n  max: 32\n"
                        + "new:\n  item: 'lovetweaks:purification'\n  rarity: rare\n  min: 1\n  max: 1\n"));
        var weights = LootSelector.RarityWeights.DEFAULT;
        Entry old = LootSelector.parseEntry(yaml.getConfigurationSection("old"), "IRON_INGOT", weights);
        assertEquals(100.0, old.weight(), "a legacy entry weighs like a common one");
        assertEquals(70.0, old.chance());
        assertEquals(Rarity.COMMON, old.rarity());
        Entry fresh = LootSelector.parseEntry(yaml.getConfigurationSection("new"), "IRON_INGOT", weights);
        assertEquals(8.0, fresh.weight(), "rarity gives the default weight");
        assertEquals(100.0, fresh.chance(), "a new-style entry accepts at 100 unless told otherwise");
        assertEquals("lovetweaks:purification", fresh.itemId());
    }

    @Test
    void shippedConfigTablesAreWellFormedAndRareDropsStayRare() throws Exception {
        YamlConfiguration cfg;
        try (var in = new InputStreamReader(getClass().getResourceAsStream("/config.yml"))) {
            cfg = YamlConfiguration.loadConfiguration(in);
        }
        var weights = LootSelector.RarityWeights.fromConfig(cfg.getConfigurationSection("caravan.lost.rarity-weights"));
        for (String type : List.of("default", "secret")) {
            List<Entry> table = LootSelector.parseTable(cfg.getConfigurationSection("caravan.lost.crates." + type), "IRON_INGOT", weights);
            assertFalse(table.isEmpty(), type);
            double total = table.stream().mapToDouble(e -> LootSelector.effectiveWeight(e, 1.0)).sum();
            double rareShare = table.stream().filter(e -> e.rarity() != Rarity.COMMON)
                    .mapToDouble(e -> LootSelector.effectiveWeight(e, 1.0)).sum() / total;
            for (Entry e : table) {
                assertTrue(e.weight() > 0 && e.chance() > 0 && e.min() <= e.max(), type + " " + e.itemId());
            }
            double cap = type.equals("default") ? 0.20 : 0.25;
            assertTrue(rareShare > 0.05 && rareShare < cap, type + " rare share " + rareShare);
        }
        // Diamonds were cut hard: the default crate yields far fewer than the old 40 % x 3-8 over a uniform pick of 6.
        List<Entry> table = LootSelector.parseTable(cfg.getConfigurationSection("caravan.lost.crates.default"), "IRON_INGOT", weights);
        Random r = new Random(2024);
        int rolls = 200_000;
        long diamonds = 0;
        for (int i = 0; i < rolls; i++) {
            var d = LootSelector.roll(table, "normal", 1.0, r);
            if (d.isPresent() && d.get().entry().itemId().equals("DIAMOND")) diamonds += d.get().count();
        }
        double perRoll = diamonds / (double) rolls;
        double oldPerRoll = (1 / 6.0) * 0.40 * 5.5;
        assertTrue(perRoll < oldPerRoll * 0.25, "diamonds per roll " + perRoll + " vs old " + oldPerRoll);
    }
}
