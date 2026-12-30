package dev.lovelace.loveshops.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lovelace.loveshops.utils.ExternalItems;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DaggerBooksTest {
    @Test
    void everyDaggerEnchantLevelIsAnExternalBook() {
        var books = DaggerBooks.all();
        assertEquals(13, books.size());
        assertEquals(13, books.stream().map(DaggerBooks::id).distinct().count());
        for (DaggerBooks book : books) assertTrue(ExternalItems.handles(book.externalId()), book.externalId());
        assertEquals("lovetweaks:book:ten:2", new DaggerBooks("ten", "Тень", 2).externalId());
    }

    @Test
    void crateBonusRespectsTheChance() {
        Random random = new Random(1);
        int books = 0;
        int second = 0;
        for (int i = 0; i < 20_000; i++) {
            assertTrue(DaggerBooks.bonus(0, random).isEmpty());
            var book = DaggerBooks.bonus(5, random);
            if (book.isPresent()) {
                books++;
                if (book.get().level() == 2) second++;
            }
        }
        assertTrue(books > 850 && books < 1150, "about 5 percent: " + books);
        assertTrue(second > books / 6 && second < books / 3, "level II is rarer: " + second);
    }
}
