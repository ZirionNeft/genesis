package dev.ifelse.zirion.genesis.config;

import com.google.gson.JsonArray;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static dev.ifelse.zirion.genesis.config.CatalogDocument.*;
import static org.junit.jupiter.api.Assertions.*;

class GameplayRulesTest {
    @Test
    void rawBytePinDetectsEvenWhitespaceChangesAndSourceIsImmutable() throws Exception {
        var bytes = CatalogFixtures.originals();
        var bundle = new CatalogLoader().load(bytes);
        var snapshot = bundle.gameplayRules();
        assertEquals(bundle.defaults().gameplayRules().sha256(), snapshot.sha256());
        var copy = snapshot.source().copy(); copy[0] = 0;
        assertNotEquals(copy[0], snapshot.source().copy()[0]);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.mutationOrder().clear());
        bytes.put(GAMEPLAY, (new String(bytes.get(GAMEPLAY), StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8));
        assertEquals("FINGERPRINT", assertThrows(ConfigurationException.class, () -> new CatalogLoader().load(bytes)).code());
        bytes.remove(GAMEPLAY);
        assertEquals("INPUT", assertThrows(ConfigurationException.class, () -> new CatalogLoader().load(bytes)).code());
    }

    @Test
    void rehashedUnsupportedVersionOrderReferenceAndMirrorAreRejected() throws Exception {
        for (String change : new String[]{"version", "order", "reference", "mirror"}) {
            var json = CatalogFixtures.coherent(); var rules = json.get(GAMEPLAY);
            String expected;
            switch (change) {
                case "version" -> { rules.addProperty("version", 2); expected = "GAMEPLAY_VERSION"; }
                case "order" -> {
                    var order = new JsonArray();
                    for (String category : new String[]{"cosmetic", "physiological", "behavioral", "magical"}) order.add(category);
                    rules.getAsJsonObject("breeding").getAsJsonObject("mutation").add("categoriesOrder", order);
                    expected = "GAMEPLAY_ALGORITHM";
                }
                case "reference" -> { rules.getAsJsonObject("references").addProperty("geneSchema", "genesis:genes@1"); expected = "GAMEPLAY_REFERENCE"; }
                default -> { rules.getAsJsonObject("taming").addProperty("initialTrust", 21); expected = "CONFIG_MIRROR"; }
            }
            var bytes = CatalogFixtures.bytes(json);
            json.get(CONFIG).getAsJsonObject("gameplayRules").addProperty("sha256", GameplayRules.digest(bytes.get(GAMEPLAY)));
            assertEquals(expected, assertThrows(ConfigurationException.class, () -> new CatalogLoader().load(CatalogFixtures.bytes(json))).code());
        }
    }

    @Test
    void rehashedMalformedOrUnsupportedTamingDefinitionsAreRejected() throws Exception {
        for (String change : new String[]{"duplicateAction", "unknownAction", "unknownCue", "noncanonicalAction", "noncanonicalCue", "missingFamily", "overlap",
                "touchGrammar", "cueGrammar", "constraints", "emptyFactors", "badFactor", "delta", "auto", "stepOrder", "unknownEffect"}) {
            var json = CatalogFixtures.coherent(); var taming = json.get(GAMEPLAY).getAsJsonObject("taming");
            var actions = taming.getAsJsonArray("actions"); var first = actions.get(0).getAsJsonObject();
            switch (change) {
                case "duplicateAction" -> actions.add(first.deepCopy());
                case "unknownAction" -> first.addProperty("id", "spawn_copy");
                case "noncanonicalAction" -> first.addProperty("id", "OFFER_FOOD");
                case "noncanonicalCue" -> first.getAsJsonArray("successCues").set(0, new com.google.gson.JsonPrimitive("HUNGRY"));
                case "unknownCue" -> first.getAsJsonArray("successCues").add("hidden_temper");
                case "missingFamily" -> taming.getAsJsonObject("cueDeckByFamily").remove("genesis:canids");
                case "overlap" -> first.getAsJsonArray("safeCues").add("hungry");
                case "touchGrammar" -> actions.get(5).getAsJsonObject().getAsJsonArray("successConditions").set(0, new com.google.gson.JsonPrimitive("roll trust"));
                case "cueGrammar" -> taming.addProperty("cueDraw", "client chooses cue");
                case "constraints" -> first.getAsJsonArray("conditions").add("free adoption");
                case "emptyFactors" -> taming.add("sameActionUseFactors", new JsonArray());
                case "badFactor" -> taming.getAsJsonArray("sameActionUseFactors").set(0, new com.google.gson.JsonPrimitive(-1));
                case "delta" -> first.getAsJsonObject("success").addProperty("trust", 999);
                case "auto" -> taming.addProperty("noMinigameFallback", "always win");
                case "stepOrder" -> taming.getAsJsonArray("stepOrder").set(0, new com.google.gson.JsonPrimitive("consume first"));
                default -> first.addProperty("freeItems", 1);
            }
            var bytes = CatalogFixtures.bytes(json);
            json.get(CONFIG).getAsJsonObject("gameplayRules").addProperty("sha256", GameplayRules.digest(bytes.get(GAMEPLAY)));
            var failure = assertThrows(ConfigurationException.class, () -> new CatalogLoader().load(CatalogFixtures.bytes(json)), change);
            assertNotEquals("FINGERPRINT", failure.code(), change);
        }
    }

    @Test
    void actionValuesAreDecodedFromSourceRatherThanCopiedAsJavaDefaults() throws Exception {
        var json = CatalogFixtures.coherent();
        json.get(GAMEPLAY).getAsJsonObject("taming").getAsJsonArray("actions").get(0).getAsJsonObject().getAsJsonObject("success").addProperty("trust", 25);
        var bytes = CatalogFixtures.bytes(json);
        json.get(CONFIG).getAsJsonObject("gameplayRules").addProperty("sha256", GameplayRules.digest(bytes.get(GAMEPLAY)));
        var rules = new CatalogLoader().load(CatalogFixtures.bytes(json)).gameplayRules().taming();
        assertEquals(25, rules.actions().get(dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId.OFFER_FOOD).success().trust());
        assertThrows(UnsupportedOperationException.class, () -> rules.repetitionFactors().clear());
    }

    @Test
    void changedRulePinCannotBePublishedByConfigOnlyReload() throws Exception {
        var bundle = new CatalogLoader().load(CatalogFixtures.originals());
        var runtime = new ConfigurationRuntime(bundle, bundle.defaults()); var before = runtime.snapshot();
        var json = ConfigLoaderTest.defaultsJson();
        json.getAsJsonObject("gameplayRules").addProperty("sha256", "0".repeat(64));
        assertEquals("GAMEPLAY_RELOAD_DENIED", assertThrows(ConfigurationException.class,
                () -> runtime.reload(ConfigLoaderTest.stream(json.toString()), "reload")).code());
        assertSame(before, runtime.snapshot());
        var override = ConfigLoaderTest.defaultsJson();
        override.getAsJsonObject("taming").addProperty("initialTrust", 25);
        var after = runtime.reload(ConfigLoaderTest.stream(override.toString()), "override");
        assertEquals(25, after.config().taming().initialTrust());
        assertEquals(20, before.config().taming().initialTrust());
        assertSame(before.catalogs().gameplayRules(), after.catalogs().gameplayRules());
    }
}
