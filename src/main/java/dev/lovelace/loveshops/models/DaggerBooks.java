package dev.lovelace.loveshops.models;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The LoveTweaks dagger enchant books the Wanderer can bring. They are built in code, not listed in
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
        return books;
    }

    private static void add(List<DaggerBooks> books, String enchant, String title, int maxLevel) {
        for (int level = 1; level <= maxLevel; level++) books.add(new DaggerBooks(enchant, title, level));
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
