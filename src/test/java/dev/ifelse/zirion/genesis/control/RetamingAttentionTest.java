package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetamingAttentionTest {
    @Test
    void onlyContinuousLookingAwayEndsContact() {
        var attention = new ReleasedWolfContact.Attention();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertFalse(attention.lost(false, 0));
        assertFalse(attention.lost(false, second));
        assertFalse(attention.lost(true, 2 * second));
        assertFalse(attention.lost(false, 3 * second));
        assertFalse(attention.lost(false, 5 * second - 1));
        assertTrue(attention.lost(false, 5 * second));
    }
}
