package dev.lovelace.loveshops.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lovelace.loveshops.utils.ExternalItems;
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
}
