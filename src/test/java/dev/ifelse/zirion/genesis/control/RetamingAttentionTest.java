package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import org.junit.jupiter.api.Test;
import dev.ifelse.zirion.genesis.control.WildObservationPage.Cue;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetamingAttentionTest {
    @Test
    void onlyQualifiedCanidsCanRecoverFromAlertOrEarlyCombat() {
        for (String role : new String[] {"Wolf_Black", "Wolf_White", "Fox"}) {
            assertTrue(PredatorFoodCue.canRecoverThreat(role, Cue.ALERT));
            assertTrue(PredatorFoodCue.canRecoverThreat(role, Cue.COMBAT));
            assertFalse(PredatorFoodCue.canRecoverThreat(role, Cue.RESTING));
            assertFalse(PredatorFoodCue.canRecoverThreat(role, Cue.FLEEING));
        }
        assertFalse(PredatorFoodCue.canRecoverThreat("Wolf_Trork_Hunter", Cue.COMBAT));
    }

    @Test
    void foodFocusCanPauseTerritoryReturnWithoutTreatingItAsCombat() {
        assertTrue(PredatorFoodCue.canHoldFocus(Cue.CALM));
        assertTrue(PredatorFoodCue.canHoldFocus(Cue.RETURNING));
        assertFalse(PredatorFoodCue.canRecoverThreat("Wolf_Black", Cue.RETURNING));
        assertFalse(PredatorFoodCue.canHoldFocus(Cue.COMBAT));
        assertFalse(PredatorFoodCue.canHoldFocus(Cue.SEARCHING));
    }

    @Test
    void onlySleepPosesAreClearedAfterWake() {
        assertTrue(PredatorFoodCue.sleepStatus("Sleep"));
        assertTrue(PredatorFoodCue.sleepStatus("Laydown"));
        assertTrue(PredatorFoodCue.sleepStatus("Wake"));
        assertFalse(PredatorFoodCue.sleepStatus("Track"));
        assertFalse(PredatorFoodCue.sleepStatus("TiltHead"));
        assertFalse(PredatorFoodCue.sleepStatus(null));
    }

    @Test
    void changingTargetsDoesNotStealOrRenewThePlayersTwoSeconds() {
        var npc = new Ref<EntityStore>(null, 1);
        var player = new Ref<EntityStore>(null, 2);
        var other = new Ref<EntityStore>(null, 3);
        long now = 123;
        long second = TimeUnit.SECONDS.toNanos(1);
        var grace = new PredatorAttackGrace();

        assertNull(grace.player(npc, false, now));
        assertSame(player, grace.player(player, true, now + 3 * second));
        assertSame(player, grace.player(null, false, now + 4 * second));
        assertSame(other, grace.player(other, true, now + 4 * second));
        assertSame(player, grace.player(player, true, now + 5 * second - 1));
        assertNull(grace.player(player, true, now + 5 * second));
        assertNull(grace.player(npc, false, now + 5 * second));
        assertNull(grace.player(null, false, now + 5 * second));
        assertSame(other, grace.player(other, true, now + 5 * second));
    }

    @Test
    void deliberateProvocationBlocksTheWindowForTheEncounter() {
        var player = new Ref<EntityStore>(null, 1);
        var grace = new PredatorAttackGrace();
        assertSame(player, grace.player(player, true, 0));
        grace.block(1);
        assertNull(grace.player(player, true, 2));
        assertNull(grace.player(player, true, TimeUnit.SECONDS.toNanos(3)));
    }

    @Test
    void onlyThePinnedRoleAttackCanBePaused() {
        assertTrue(PredatorFoodCue.isNativeAttack("Wolf_Black", "Root_NPC_Wolf_Attack"));
        assertTrue(PredatorFoodCue.isNativeAttack("Fox", "Root_NPC_Fox_Attack"));
        assertFalse(PredatorFoodCue.isNativeAttack("Wolf_Black", "Root_NPC_Fox_Attack"));
        assertTrue(PredatorFoodCue.isNativeAttack("Wolf_White", "Root_NPC_Wolf_Attack"));
        assertFalse(PredatorFoodCue.isNativeAttack("Fox", "Root_Secondary_Consume_Food_T1"));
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
    void onlyContinuousLookingAwayEndsInterestOrContact() {
        var attention = new ReleasedWolfContact.Attention();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertFalse(attention.lost(false, 0));
        assertFalse(attention.lost(false, second));
        assertFalse(attention.lost(true, 2 * second));
        assertFalse(attention.lost(false, 3 * second));
        assertFalse(attention.lost(false, 5 * second - 1));
        assertTrue(attention.lost(false, 5 * second));
    }

    @Test
    void finalReactionDoesNotConsumeTheLookAwayGracePeriod() {
        var attention = new ReleasedWolfContact.Attention();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertFalse(attention.lost(false, 0));
        attention.holdUntil(4 * second);
        assertFalse(attention.lost(false, 3 * second));
        assertFalse(attention.lost(false, 4 * second));
        assertTrue(attention.lost(false, 6 * second));
    }

    @Test
    void turningAroundPutsTheAnimalBehindThePlayersHorizontalView() {
        assertTrue(ReleasedWolfContact.facing(0, -4, 0));
        assertFalse(ReleasedWolfContact.facing(0, -4, (float) Math.PI));
        assertTrue(ReleasedWolfContact.facing(0, 4, (float) Math.PI));
        assertFalse(ReleasedWolfContact.facing(4, 0, (float) (Math.PI / 2)));
    }
}
