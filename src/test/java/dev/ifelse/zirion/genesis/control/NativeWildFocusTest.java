package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.npc.role.builders.BuilderRoleVariant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeWildFocusTest {
    @Test void acceptsOnlyVariantOfTheExpectedBaseRole() {
        var variant = new BuilderRoleVariant() {
            @Override
            public int getReferenceIndex() {
                return 7;
            }
        };
        assertTrue(NativeWildFocus.Bindings.usesBase(variant, 7));
        assertFalse(NativeWildFocus.Bindings.usesBase(variant, 8));
        assertFalse(NativeWildFocus.Bindings.usesBase(new Object(), 7));
    }
}
