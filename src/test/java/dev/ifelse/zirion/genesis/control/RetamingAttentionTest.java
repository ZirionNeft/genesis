package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;
import dev.ifelse.zirion.genesis.control.WildObservationPage.Cue;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetamingAttentionTest {
    @Test
    void foodCanCalmFoxAlertBeforeCombat() {
        assertTrue(PredatorFoodCue.canCalmAlert("Fox", Cue.ALERT));
        assertFalse(PredatorFoodCue.canCalmAlert("Fox", Cue.COMBAT));
        assertFalse(PredatorFoodCue.canCalmAlert("Fox", Cue.RESTING));
        assertFalse(PredatorFoodCue.canCalmAlert("Fox", Cue.FLEEING));
        assertFalse(PredatorFoodCue.canCalmAlert("Wolf_Black", Cue.ALERT));
    }

    @Test
    void foodPressureRequiresFiveContinuousSecondsWithinTwoBlocks() {
        var pressure = new FoodPressure();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertFalse(pressure.expired(2, true, 0));
        assertFalse(pressure.expired(2.01, true, 4 * second));
        assertFalse(pressure.expired(1, true, 5 * second));
        assertFalse(pressure.expired(1, false, 9 * second));
        assertFalse(pressure.expired(2, true, 10 * second));
        assertFalse(pressure.expired(2, true, 15 * second - 1));
        assertTrue(pressure.expired(2, true, 15 * second));
    }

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
