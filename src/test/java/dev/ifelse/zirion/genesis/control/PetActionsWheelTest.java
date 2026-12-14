package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.ApplyLookType;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.protocol.RotationType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PetActionsWheelTest {
    @Test
    void openingTheWheelDoesNotDisableMouseLook() {
        var camera = PetActions.pointerCamera();
        assertTrue(camera.sendMouseMotion);
        assertTrue(camera.allowPitchControls);
        assertNull(camera.lookMultiplier);
    }

    @Test
    void petPoseMovesTheCameraIndependentlyOfThePlayersFacing() {
        var look = new Direction(1.2f, -0.3f, 0);
        var camera = PetAnimations.orbitCamera(look);
        assertEquals(look, camera.rotation);
        assertEquals(RotationType.Custom, camera.rotationType);
        assertEquals(ApplyLookType.Rotation, camera.applyLookType);
        assertTrue(camera.allowPitchControls);
        assertTrue(camera.followAttachedEntity);
        assertNull(camera.lookMultiplier);
    }

    @Test
    void distanceLimitIncludesTwelveBlocks() {
        assertTrue(PetActions.inWheelRange(0));
        assertTrue(PetActions.inWheelRange(12 * 12));
        assertFalse(PetActions.inWheelRange(145));
        assertFalse(PetActions.inWheelRange(Double.NaN));
    }

    @Test
    void picksTheCommandInTheDirectionOfThePointer() {
        assertEquals(PetActions.Action.FOLLOW, PetActions.sector(9, -35));
        assertEquals(PetActions.Action.STAY, PetActions.sector(-35, -9));
        assertEquals(PetActions.Action.TOUCH, PetActions.sector(35, 9));
        assertEquals(PetActions.Action.CARD, PetActions.sector(-9, 35));
    }

    @Test
    void releasingWithoutLeavingTheCenterSelectsNothing() {
        assertNull(PetActions.sector(0, 0));
        assertNull(PetActions.sector(8, -8));
    }
}
