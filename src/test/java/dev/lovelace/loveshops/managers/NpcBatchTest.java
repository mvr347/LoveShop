package dev.lovelace.loveshops.managers;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NpcBatchTest {

    @Test
    void batchesCoverEveryNpcExactlyOnce() {
        int total = 10, size = 4, from = 0, seen = 0;
        while (from < total) {
            int end = NpcManager.batchEnd(from, size, total);
            seen += end - from;
            from = end;
        }
        assertEquals(total, seen);
    }

    @Test
    void lastBatchIsClippedAndTinySizeStillProgresses() {
        assertEquals(10, NpcManager.batchEnd(8, 4, 10));
        assertEquals(1, NpcManager.batchEnd(0, 0, 10), "size 0 must not loop forever");
        assertEquals(0, NpcManager.batchEnd(0, 4, 0));
    }
}
