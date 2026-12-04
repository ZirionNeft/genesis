package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class OfferFoodInteractionTest {
    @Test void foodPromptDoesNotCallUninitializedNativeInteractionTracking() throws Exception {
        try (var input = OfferFoodInteraction.class.getResourceAsStream("OfferFoodInteraction.class")) {
            assertNotNull(input);
            var constants = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertFalse(constants.contains("setInteractable"));
            assertTrue(constants.contains("InteractableUpdate"));
            assertTrue(constants.contains("EntityViewer"));
        }
    }
}
