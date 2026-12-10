package dev.ifelse.zirion.genesis.prototype.compatibility;

import org.bson.*;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ContactDataSnapshotTest {
    private static BsonDocument data() {
        return BsonDocument.parse("""
                {"Schema":1,"Components":{"UUID":{"Id":"same"},"NPC":{"RoleName":"Fox","PathManager":{"cursor":7},"LeashPos":{"X":1}},
                "EntityStats":{"Stats":{"Health":{"Value":19,"Modifiers":{"other:buff":{"Amount":7}}}}},
                "StorageInventory":{"items":["fibre:2"]},"other:opaque":{"value":"untouched"},"<root>":{"value":"independent"},
                "Transform":{"x":1},"HeadRotation":{"yaw":1},"Velocity":{"x":0},"MarkedEntitySupport":{"target":"previous"}}}
                """);
    }
    @Test void onlyExplicitTransientBehaviourAndLocomotionAreExcluded() {
        var before = data(); var snapshot = new ContactDataSnapshot(before); var after = before.clone(); var components = after.getDocument("Components");
        components.getDocument("NPC").put("RoleName", new BsonString("Genesis_ContactProbe_Fox"));
        components.getDocument("NPC").put("PathManager", new BsonDocument());
        for (String key : Set.of("Transform", "HeadRotation", "Velocity", "MarkedEntitySupport")) components.put(key, new BsonDocument());
        assertTrue(snapshot.differences(after).isEmpty()); assertEquals(data(), before);
    }
    @Test void currentHealthInventoryBuffsOpaqueDataAndLeashRemainProtected() {
        for (String key : Set.of("EntityStats", "StorageInventory", "other:opaque", "UUID", "<root>")) {
            var before = data(); var after = before.clone(); after.getDocument("Components").put(key, new BsonDocument());
            assertEquals(Set.of(key), new ContactDataSnapshot(before).differences(after));
        }
        var after = data(); after.getDocument("Components").getDocument("NPC").put("LeashPos", new BsonDocument("X", new BsonInt32(2)));
        assertEquals(Set.of("NPC"), new ContactDataSnapshot(data()).differences(after));
    }
    @Test void exactChangedPathsIdentifyHealthRegenWithoutIgnoringOtherStatData() {
        var before = data(); var after = before.clone();
        after.getDocument("Components").getDocument("EntityStats").getDocument("Stats").getDocument("Health").put("Value", new BsonInt32(21));
        assertEquals(Set.of("/Components/EntityStats/Stats/Health/Value"), new ContactDataSnapshot(before).paths(after));
        after.getDocument("Components").getDocument("EntityStats").getDocument("Stats").getDocument("Health").remove("Modifiers");
        assertEquals(2, new ContactDataSnapshot(before).paths(after).size());
    }
    @Test void snapshotIsDefensiveAndNewDataCannotBeMistakenForAnOldBaseline() {
        var old = data(); var current = old.clone(); current.getDocument("Components").put("other:opaque", new BsonDocument("progress", new BsonInt32(42)));
        var fresh = new ContactDataSnapshot(current); var frozen = new ContactDataSnapshot(old);
        assertTrue(fresh.differences(current.clone()).isEmpty()); assertEquals(Set.of("other:opaque"), frozen.differences(current));
        current.getDocument("Components").put("other:opaque", new BsonDocument()); assertEquals(Set.of("other:opaque"), fresh.differences(current));
    }
    @Test void rootFieldsAndIndependentComponentWithSimilarNameNeverCollide() {
        var before = data(); var after = before.clone(); after.put("Schema", new BsonInt32(2));
        assertEquals(Set.of("<root:Schema>"), new ContactDataSnapshot(before).differences(after));
        after = before.clone(); after.getDocument("Components").put("<root>", new BsonDocument());
        assertEquals(Set.of("<root>"), new ContactDataSnapshot(before).differences(after));
    }
    @Test void foreignNamesCannotMasqueradeAsTheHealthRegenPath() {
        var before = data(); var after = before.clone();
        after.getDocument("Components").put("EntityStats/Stats/Health/Value", new BsonInt32(1));
        assertEquals(Set.of("/Components/EntityStats~1Stats~1Health~1Value"), new ContactDataSnapshot(before).paths(after));
    }
    @Test void deadStateIsNotFilteredOutByTheComparator() {
        var before = data(); var dead = before.clone(); dead.getDocument("Components").put("Death", new BsonDocument());
        assertEquals(Set.of("Death"), new ContactDataSnapshot(before).differences(dead));
    }
    @Test void ordinaryWorldOrMissingSentinelCannotEnableTheMutatingProbe() {
        String id = UUID.randomUUID().toString(); var lab = Path.of("run", ActiveContactProbe.DIRECTORY);
        assertEquals(UUID.fromString(id), ActiveContactProbe.validateScope(lab, id, id + "\n"));
        for (Path path : new Path[]{Path.of("run"), Path.of("/"), Path.of("run", "other-world")}) {
            assertThrows(IllegalArgumentException.class, () -> ActiveContactProbe.validateScope(path, id, id));
        }
        for (String sentinel : new String[]{"", UUID.randomUUID().toString(), id + "\nother"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> ActiveContactProbe.validateScope(lab, id, sentinel));
        }
        assertThrows(IllegalArgumentException.class, () -> ActiveContactProbe.validateScope(lab, id.toUpperCase(), id.toUpperCase()));
    }
    @Test void witnessCloneIsIndependentAndNeverAControlGrant() {
        var witness = new ContactPreservationWitness("progress=42;deadline=fixed"); var clone = witness.clone();
        assertNotSame(witness, clone); assertEquals(witness.payload(), clone.payload());
        assertEquals("inert", new ContactPreservationWitness().payload());
    }
}
