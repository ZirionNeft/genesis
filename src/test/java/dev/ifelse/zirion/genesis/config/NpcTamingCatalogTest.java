package dev.ifelse.zirion.genesis.config;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NpcTamingCatalogTest {
    @Test void resolvesLegacyIdsAndKeepsWildPolicyFingerprints() {
        var catalog = NpcTamingCatalog.bundled();
        var bundle = new CatalogLoader().loadBundled(getClass().getClassLoader());
        catalog.validateFounders(bundle);
        var savedDigests = Map.of(
                "WOLF_BLACK", "88bafd906e9de8c8bed98482344dbec106ba29b86a9985f36b71c185faeea526",
                "WOLF_WHITE", "d5d68555dbef8c5db482d9c508ee6779e99358ecbf7bb80683f4fc01f676b051",
                "FOX", "8d841abcc2b447e24e9efd4290ca61b393a68706ecfbd097037ff9b4f275b26d");
        for (var binding : catalog.bindings()) {
            assertSame(binding, catalog.forSource(binding.source()));
            assertSame(binding, catalog.forControlled(binding.controlled()));
            var policy = binding.observation().distribution(bundle);
            policy.validate(bundle);
            if (savedDigests.containsKey(binding.storageId()))
                assertEquals(savedDigests.get(binding.storageId()), policy.reference().sha256());
        }
        var black = catalog.forId("WOLF_BLACK");
        var white = catalog.forId("WOLF_WHITE");
        assertSame(black, catalog.forSource("Wolf_Black"));
        assertSame(white, catalog.forSource("Wolf_White"));
        assertSame(white, catalog.forControlled("Genesis_Owned_Wolf_White"));
        var fox = catalog.forId("FOX");
        assertNotNull(fox);
        assertSame(fox, catalog.forSource("Fox"));
        assertEquals(black.observation().founder(), white.observation().founder());
        assertEquals("Wolf_Black", white.baseWildRole());
        assertNull(catalog.forSource("Unknown"));
    }

    @Test void rejectsAmbiguousBindingsAndMissingBaseRoles() throws IOException {
        try (var input = getClass().getResourceAsStream("/genesis/hytale/taming-npcs-v1.json")) {
            var source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            var duplicate = source.replace("\"FOX\"", "\"WOLF_BLACK\"");
            var missingBase = source.replace("\"baseWildRole\": \"Wolf_Black\"", "\"baseWildRole\": \"Unknown\"");
            assertEquals("DUPLICATE", assertThrows(ConfigurationException.class, () -> load(duplicate)).code());
            assertEquals("TAMING_NPCS", assertThrows(ConfigurationException.class, () -> load(missingBase)).code());
        }
    }

    @Test void rejectsUnknownFoundersAndHybridFormsBeforeGameplay() throws IOException {
        var bundle = new CatalogLoader().loadBundled(getClass().getClassLoader());
        try (var input = getClass().getResourceAsStream("/genesis/hytale/taming-npcs-v1.json")) {
            var source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            for (var invalid : List.of("genesis:missing", "genesis:wolf_fox", "genesis:horse")) {
                var catalog = load(source.replace("\"genesis:fox\"", "\"" + invalid + "\""));
                var failure = assertThrows(ConfigurationException.class, () -> catalog.validateFounders(bundle), invalid);
                assertEquals("/genesis/hytale/taming-npcs-v1.json#/bindings/2/founder", failure.path());
            }
        }
    }

    private static NpcTamingCatalog load(String source) {
        return NpcTamingCatalog.load(new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
    }
}
