package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.InteractionType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BushCamouflageTest {
    @Test void stealthUsesTheNativeAbility2KeyAsTheLowestPriorityFallback() {
        assertTrue(BushCamouflage.hotkey(InteractionType.Ability2, "Root_Genesis_Bush_Stealth"));
        assertFalse(BushCamouflage.hotkey(InteractionType.Ability3, "Root_Genesis_Bush_Stealth"));
        assertFalse(BushCamouflage.hotkey(InteractionType.Ability2, "Root_Weapon_Sword_Signature_Vortexstrike"));
        assertFalse(BushCamouflage.hotkey(InteractionType.Ability2, "Root_Genesis_Bush_Stealth_Old"));
    }

    @Test void combatBlocksActivationUntilTheNativeOutOfCombatDelayExpires() {
        var last = Instant.parse("2026-12-05T00:00:00Z");
        var delay = Duration.ofSeconds(10);
        assertTrue(BushCamouflage.inCombatAt(last, last.plusSeconds(9), delay));
        assertFalse(BushCamouflage.inCombatAt(last, last.plusSeconds(10), delay));
        assertFalse(BushCamouflage.inCombatAt(null, last, delay));
    }

    @Test void intentionalActionsBreakStealthAndPassivePickupDoesNot() {
        assertTrue(BushCamouflage.breaksStealth(InteractionType.Primary));
        assertTrue(BushCamouflage.breaksStealth(InteractionType.Secondary));
        assertTrue(BushCamouflage.breaksStealth(InteractionType.Ability2));
        assertTrue(BushCamouflage.breaksStealth(InteractionType.Use));
        assertFalse(BushCamouflage.breaksStealth(InteractionType.Pickup));
        assertFalse(BushCamouflage.breaksStealth(InteractionType.SwapTo));
        assertFalse(BushCamouflage.breaksStealth(InteractionType.Held));
    }

    @Test void activeCamouflageHidesAlreadyDetectedPlayersUntilFourBlocks() {
        assertTrue(BushCamouflage.hiddenAt(true, true, 16.01));
        assertFalse(BushCamouflage.hiddenAt(true, true, 16));
        assertTrue(BushCamouflage.hiddenAt(false, false, 64.01));
        assertFalse(BushCamouflage.hiddenAt(false, false, 64));
        assertFalse(BushCamouflage.hiddenAt(false, true, 100));
        assertFalse(BushCamouflage.hiddenAt(true, false, Double.POSITIVE_INFINITY));
        assertTrue(PredatorFoodCue.isPredatorStrike("Wolf_White", "Root_NPC_Wolf_Attack"));
        assertTrue(PredatorFoodCue.camouflageRole("Fox"));
        assertFalse(PredatorFoodCue.camouflageRole("Wolf_Trork_Hunter"));
        assertTrue(PredatorFoodCue.acceptsMeat("Wolf_White"));
    }
}
