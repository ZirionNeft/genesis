package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.corecomponents.utility.BodyMotionNothing;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.BuilderBodyMotionNothing;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeBindingContextTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    @BeforeAll static void verify() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); }

    @Test void equalTraversalGraphsDoNotProveEqualNativeContext() {
        var source = NativeMotionStateTest.timer(1, 1, NativeMotionStateTest.nothing());
        var target = NativeMotionStateTest.timer(1, 1, NativeMotionStateTest.nothing());
        source.setContext(null, 3); target.setContext(null, 7);
        var sourceGraph = NativeTimerLayout.visitNodes(artifact, roots(source, null), (p,n) -> { });
        var targetGraph = NativeTimerLayout.visitNodes(artifact, roots(target, null), (p,n) -> { });
        assertEquals(sourceGraph, targetGraph);
        assertNotEquals(source.getIndex(), target.getIndex());
        assertThrows(IllegalArgumentException.class, () -> inspect(source).requireMatch(inspect(target)));
    }
    @Test void equivalentNewObjectsRebindParentOnlyClosureAndExplicitAnchors() {
        var sourceAnchor = NativeMotionStateTest.nothing(); var targetAnchor = NativeMotionStateTest.nothing();
        var sourceParent = NativeMotionStateTest.nothing(); var targetParent = NativeMotionStateTest.nothing();
        sourceParent.setContext(sourceAnchor, 9); targetParent.setContext(targetAnchor, 9);
        var source = NativeMotionStateTest.nothing(); var target = NativeMotionStateTest.nothing();
        source.setContext(sourceParent, 4); target.setContext(targetParent, 4);
        var captured = NativeBindingContext.inspect(artifact, roots(source, null), Map.of("role", sourceAnchor));
        var rebound = NativeBindingContext.inspect(artifact, roots(target, null), Map.of("role", targetAnchor));
        captured.requireMatch(rebound);
        assertEquals(2, captured.nodes().size());
        assertEquals(List.of(), captured.nodes().get(1).paths());
        assertEquals("anchor/role", captured.nodes().get(1).parent());
        assertEquals(captured, NativeBindingContext.Snapshot.decode(BsonDocument.parse(captured.bson().toJson())));
        assertEquals(captured.sha256(), rebound.sha256());
        assertSame(targetParent, target.getParent()); assertEquals(4, target.getIndex());
        assertThrows(UnsupportedOperationException.class, () -> captured.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> captured.nodes().getFirst().paths().clear());
        assertThrows(UnsupportedOperationException.class, () -> captured.anchors().clear());
    }
    @Test void equalGraphsWithDifferentParentAliasesAreRejected() {
        var parent = NativeMotionStateTest.nothing();
        var first = NativeMotionStateTest.nothing(); var second = NativeMotionStateTest.nothing();
        first.setContext(parent, 0); second.setContext(parent, 1);
        var source = NativeBindingContext.inspect(artifact, roots(first, second), Map.of());
        second.setContext(NativeMotionStateTest.nothing(), 1);
        var target = NativeBindingContext.inspect(artifact, roots(first, second), Map.of());
        assertEquals(source.graph(), target.graph()); assertNotEquals(source.nodes(), target.nodes());
        assertThrows(IllegalArgumentException.class, () -> source.requireMatch(target));
    }
    @Test void contextFailurePreventsEvenAnAlreadyPreparedTimerWrite() {
        var source = NativeMotionStateTest.nothing(); var target = NativeMotionStateTest.nothing();
        source.setContext(null, 1); target.setContext(null, 2);
        var context = inspect(source);
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false);
        var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var checkpoint = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> checkpoint.prepareRestore(scope, timers),
                () -> { context.requireMatch(inspect(target)); return () -> { }; })));
        assertEquals(4, timer.getValue()); assertEquals(2, target.getIndex()); assertNull(target.getParent());
    }
    @Test void anchorAndTraversedAliasesAreExplicitAndClosed() {
        var root = NativeMotionStateTest.nothing(); var parent = NativeMotionStateTest.nothing(); root.setContext(parent, 0);
        var anchored = NativeBindingContext.inspect(artifact, roots(root, null), Map.of("role", parent));
        assertThrows(IllegalArgumentException.class, () -> anchored.requireMatch(inspect(root)));
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.inspect(artifact, roots(root, null), Map.of("role", parent, "other", parent)));
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.inspect(artifact, roots(root, null), Map.of("role", root)));
        var aliased = NativeBindingContext.inspect(artifact, roots(root, root), Map.of());
        assertEquals(List.of("interaction", "main"), aliased.nodes().getFirst().paths());
    }
    @Test void foreignContextIsRejectedBeforeCallingItsGetters() {
        var root = NativeMotionStateTest.nothing();
        var foreign = new BodyMotionNothing(new BuilderBodyMotionNothing()) {
            @Override public IAnnotatedComponent getParent() { throw new AssertionError("Foreign getter must not run"); }
        };
        root.setContext(foreign, 0);
        assertThrows(IllegalArgumentException.class, () -> inspect(root));
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.inspect(artifact, roots(null, null), Map.of("role", foreign)));
    }
    @Test void cyclesAndExcessiveParentOnlyDepthAreRejected() {
        var root = NativeMotionStateTest.nothing(); root.setContext(root, 0);
        assertThrows(IllegalArgumentException.class, () -> inspect(root));
        IAnnotatedComponent parent = null;
        for (int i = 0; i < 129; i++) { var node = NativeMotionStateTest.nothing(); node.setContext(parent, i); parent = node; }
        var deep = parent;
        assertThrows(IllegalArgumentException.class, () -> inspect(deep));
    }
    @Test void unboundLinksUnknownAnchorsAndOrphanNodesAreRejected() {
        for (var parent : List.of("node/1", "node/9999", "node/-1", "node/00", "anchor/missing")) {
            assertThrows(IllegalArgumentException.class, () -> new NativeBindingContext.Snapshot("a".repeat(64), Map.of(), List.of(node(List.of("main"), parent))));
        }
        assertThrows(IllegalArgumentException.class, () -> new NativeBindingContext.Snapshot("a".repeat(64), Map.of(),
                List.of(node(List.of("main"), "null"), node(List.of(), "null"))));
    }
    @Test void duplicateAndInvalidPathsCannotDescribeTwoObjects() {
        assertThrows(IllegalArgumentException.class, () -> node(List.of("main", "main"), "null"));
        assertThrows(IllegalArgumentException.class, () -> node(List.of("foreign/0"), "null"));
        assertThrows(IllegalArgumentException.class, () -> new NativeBindingContext.Snapshot("a".repeat(64), Map.of(),
                List.of(node(List.of("main"), "null"), node(List.of("main"), "null"))));
    }
    @Test void contextCodecRejectsUnknownSchemaFieldsAndDuplicateAnchors() {
        var anchor = NativeMotionStateTest.nothing(); var root = NativeMotionStateTest.nothing(); root.setContext(anchor, 0);
        var valid = NativeBindingContext.inspect(artifact, roots(root, null), Map.of("role", anchor)).bson();
        var version = valid.clone(); version.put("Schema", new BsonInt32(2));
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.Snapshot.decode(version));
        var unknown = valid.clone(); unknown.put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.Snapshot.decode(unknown));
        var nested = valid.clone(); nested.getArray("Nodes").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.Snapshot.decode(nested));
        var duplicate = valid.clone(); duplicate.getArray("Anchors").add(duplicate.getArray("Anchors").getFirst());
        assertThrows(IllegalArgumentException.class, () -> NativeBindingContext.Snapshot.decode(duplicate));
    }
    @Test void boundedPayloadsRejectOversizedNodeAndAnchorCollections() {
        var one = node(List.of("main"), "null");
        assertThrows(IllegalArgumentException.class, () -> new NativeBindingContext.Snapshot("a".repeat(64), Map.of(), Collections.nCopies(4097, one)));
        var anchors = new TreeMap<String,String>();
        for (int i = 0; i < 9; i++) anchors.put("a"+i, one.type());
        assertThrows(IllegalArgumentException.class, () -> new NativeBindingContext.Snapshot("a".repeat(64), anchors, List.of()));
    }
    private static NativeBindingContext.Node node(List<String> paths, String parent) {
        return new NativeBindingContext.Node(BodyMotionNothing.class.getName(), paths, 0, parent);
    }
    private static NativeBindingContext.Snapshot inspect(IAnnotatedComponent root) { return NativeBindingContext.inspect(artifact, roots(root, null), Map.of()); }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", null); return roots;
    }
}
