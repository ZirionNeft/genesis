package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.ActionBase;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.corecomponents.utility.ActionSequence;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.BuilderActionSequence;
import com.hypixel.hytale.server.npc.instructions.Action;
import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NativeInstructionInventoryTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    @BeforeAll static void setup() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); }

    @Test void inheritedFlagsAreSeparatedFromUnreviewedSubclassAndConfigurationFieldsWithoutChangingNativeState() {
        var action = action(); action.setOnce(); action.activate(null, null);
        var report = NativeInstructionInventory.inspect(artifact, roots(action, null, null));
        var fields = report.types().getFirst().fields();
        assertTrue(action.isTriggered()); assertTrue(action.isActivated());
        assertEquals(Set.of("active", "triggered"), new HashSet<>(fields.stream()
                .filter(f -> f.coverage() == NativeInstructionInventory.Coverage.SELECTED_BASE_FLAG).map(NativeInstructionInventory.FieldInfo::name).toList()));
        var once = fields.stream().filter(f -> f.owner().equals(ActionBase.class.getName()) && f.name().equals("once")).findFirst().orElseThrow();
        assertEquals(NativeInstructionInventory.Coverage.UNREVIEWED, once.coverage());
        var timer = fields.stream().filter(f -> f.name().equals("timer")).findFirst().orElseThrow();
        assertEquals(NativeInstructionInventory.Storage.FINAL_REFERENCE, timer.storage());
        assertEquals(NativeInstructionInventory.Coverage.UNREVIEWED, timer.coverage());
        assertFalse(report.bson().getBoolean("CompleteRestoration").getValue());
        assertTrue(fields.stream().anyMatch(f -> f.owner().equals(ActionTimer.class.getName()) && f.storage() == NativeInstructionInventory.Storage.WRITABLE_SLOT));
    }

    @Test void hiddenNestedListFieldIsVisibleEvenThoughAnnotatedChildrenFlattenTheList() {
        var action = action(); var list = new ActionList(new Action[]{action});
        var sequence = new ActionSequence(new BuilderActionSequence() {
            @Override public ActionList getActionList(BuilderSupport ignored) { return list; }
        }, null);
        var report = NativeInstructionInventory.inspect(artifact, roots(sequence, null, null));
        var type = report.types().stream().filter(t -> t.type().equals(ActionSequence.class.getName())).findFirst().orElseThrow();
        var field = type.fields().stream().filter(f -> f.name().equals("actions")).findFirst().orElseThrow();
        assertEquals(ActionList.class.getName(), field.type());
        assertEquals(NativeInstructionInventory.Storage.FINAL_REFERENCE, field.storage());
        assertEquals(NativeInstructionInventory.Coverage.UNREVIEWED, field.coverage());
        assertTrue(report.actionListFields().stream().anyMatch(f -> f.name().equals("actionIndex") && f.storage() == NativeInstructionInventory.Storage.WRITABLE_SLOT));
        assertEquals(2, report.objects());
    }

    @Test void sharedObjectsKeepAllPathsButDistinctObjectsOfTheSameClassAreCountedSeparately() {
        var shared = action();
        var aliased = NativeInstructionInventory.inspect(artifact, roots(shared, shared, null));
        var distinct = NativeInstructionInventory.inspect(artifact, roots(action(), action(), null));
        assertEquals(1, aliased.objects()); assertEquals(2, aliased.paths());
        assertEquals(2, distinct.objects()); assertEquals(2, distinct.paths());
        assertEquals(aliased.graph(), distinct.graph()); // Structural hash alone does not prove aliases or full binding.
        assertNotEquals(aliased.types(), distinct.types());
        assertThrows(UnsupportedOperationException.class, () -> aliased.types().getFirst().paths().clear());
        assertThrows(UnsupportedOperationException.class, () -> aliased.types().getFirst().fields().clear());
    }

    @Test void foreignImplementationsAndIncompleteRootsAreRejected() {
        var foreign = new ActionTimer(new BuilderActionTimerContinue() {
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
        }, null) { };
        assertThrows(IllegalArgumentException.class, () -> NativeInstructionInventory.inspect(artifact, roots(foreign, null, null)));
        assertThrows(IllegalArgumentException.class, () -> NativeInstructionInventory.inspect(artifact, Map.of("main", action())));
    }

    @Test void staticFieldsAreOmittedAndSchemaOrderingDoesNotDependOnRootMapOrder() {
        var roots = roots(action(), null, null);
        var reverse = new LinkedHashMap<String, IAnnotatedComponent>();
        reverse.put("interaction", null); reverse.put("main", roots.get("main")); reverse.put("death", null);
        var first = NativeInstructionInventory.inspect(artifact, roots);
        assertEquals(first.bson(), NativeInstructionInventory.inspect(artifact, reverse).bson());
        assertTrue(first.actionListFields().stream().noneMatch(f -> f.name().equals("EMPTY_ACTION_LIST")));
        assertEquals(Set.of("actions", "blocking", "atomic", "actionIndex"), new HashSet<>(first.actionListFields().stream().map(NativeInstructionInventory.FieldInfo::name).toList()));
    }

    private static ActionTimer action() {
        return new ActionTimer(new BuilderActionTimerContinue() {
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
        }, null);
    }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction, IAnnotatedComponent death) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", death); return roots;
    }
}
