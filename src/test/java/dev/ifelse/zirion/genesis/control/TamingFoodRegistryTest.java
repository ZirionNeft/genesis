package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TamingFoodRegistryTest {
    @Test
    void publishesOnlyFrozenSpeciesBindingsAndRejectsLateRegistration() {
        var registry = new TamingFoodRegistry();
        var catalog = NpcTamingCatalog.bundled();
        var wolf = catalog.forSource("Wolf_Black").observation().founder();
        var fox = catalog.forSource("Fox").observation().founder();
        assertEquals(wolf, catalog.forSource("Wolf_White").observation().founder());
        var custom = new TamingFoodRegistry.Food(wolf, "test_meat", 3, Set.of());
        registry.register(custom);
        assertNull(registry.get(wolf, custom.itemId()));
        assertThrows(IllegalStateException.class, () -> registry.register(custom));

        registry.freeze();
        registry.freeze();
        assertSame(custom, registry.get(wolf, custom.itemId()));
        assertNull(registry.get(fox, custom.itemId()));
        assertEquals(2, registry.get(fox, "Food_Beef_Raw").suitability());
        assertThrows(IllegalStateException.class, () -> registry.register(
                new TamingFoodRegistry.Food(fox, custom.itemId(), 1, Set.of())));
    }
}
