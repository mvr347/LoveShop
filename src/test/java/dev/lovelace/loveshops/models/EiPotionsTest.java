package dev.lovelace.loveshops.models;

import dev.lovelace.loveshops.utils.ExternalItems;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class EiPotionsTest {
    @Test
    void everyPotionResolvesThroughExecutableItemsAndTheBonusFollowsItsChance() {
        assertEquals(3, EiPotions.all().size());
        for (EiPotions potion : EiPotions.all()) assertTrue(ExternalItems.handles(potion.externalId()));
        var random = new Random(1);
        for (int i = 0; i < 100; i++) {
            assertTrue(EiPotions.bonus(0, random).isEmpty());
            assertTrue(EiPotions.bonus(100, random).isPresent());
        }
    }
}
