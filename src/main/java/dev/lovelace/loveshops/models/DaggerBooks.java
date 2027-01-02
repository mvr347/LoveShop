package dev.lovelace.loveshops.models;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;

/**
 * The LoveTweaks enchant books the Wanderer can bring. They are built in code, not listed in
 * {@code wanderer.items-pool}: a server's existing list is never extended by an update.
 */
public record DaggerBooks(String enchant, String title, int level) {
    private static final String[] ROMAN = {"I", "II"};

    /** Every dagger enchant at every level it has (LoveTweaks {@code CustomEnchantType}, target DAGGER). */
    public static List<DaggerBooks> all() {
        List<DaggerBooks> books = new ArrayList<>();
        add(books, "iznurenie", "Изнурение", 2);
        add(books, "socrushenie", "Сокрушение", 2);
        add(books, "raskol", "Раскол", 2);
        add(books, "udar_ispodtishka", "Удар исподтишка", 2);
        add(books, "ten", "Тень", 2);
        add(books, "krovopiyca", "Кровопийца", 1);
        add(books, "zhazhda_krovi", "Жажда крови", 2);
        // 2027-01-02: weapon and chestplate enchants that replaced the broken ExecutableItems books.
        add(books, "krovotochenie", "Кровотечение", 2);
        add(books, "bronelom", "Бронеломщик", 2);
        add(books, "tverdost", "Твёрдость", 1);
        return books;
    }

    private static void add(List<DaggerBooks> books, String enchant, String title, int maxLevel) {
        for (int level = 1; level <= maxLevel; level++) books.add(new DaggerBooks(enchant, title, level));
    }

    /**
     * The bonus book of a lost caravan crate: with {@code chancePercent} one random book, level I three times as
     * often as level II (the same ratio as the Wanderer's default weights).
     */
    public static Optional<DaggerBooks> bonus(double chancePercent, Random random) {
        if (random.nextDouble() * 100.0 >= chancePercent) return Optional.empty();
        List<DaggerBooks> weighted = new ArrayList<>();
        for (DaggerBooks book : all()) {
            for (int i = book.level() == 1 ? 3 : 1; i > 0; i--) weighted.add(book);
        }
        return Optional.of(weighted.get(random.nextInt(weighted.size())));
    }

    /** Pool id, also the key for a price override in prices.yml (wanderer). */
    public String id() {
        return "dagger_book_" + enchant + "_" + level;
    }

    public String externalId() {
        return String.format(Locale.ROOT, "lovetweaks:book:%s:%d", enchant, level);
    }

    public String name() {
        return "<light_purple>Книга: " + title + " " + ROMAN[level - 1] + "</light_purple>";
    }
}
