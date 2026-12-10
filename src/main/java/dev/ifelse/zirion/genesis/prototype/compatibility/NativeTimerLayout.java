package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.MotionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.SensorTimer;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponentCollection;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BiConsumer;

/** A bounded structural guard for instruction trees and transition queues; not a fingerprint of all role definitions. */
record NativeTimerLayout(String graphSha256, List<List<String>> consumersBySlot) {
    private static final int MAX_NODES = 4096, MAX_DEPTH = 128;

    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.SENSOR); Objects.requireNonNull(Access.ACTION); }
        catch (LinkageError | RuntimeException failure) { throw new IOException("Native timer consumer access unavailable", failure); }
    }

    NativeTimerLayout {
        if (graphSha256 == null || !graphSha256.matches("[0-9a-f]{64}") || consumersBySlot.size() > 64) {
            throw new IllegalArgumentException("Invalid timer graph layout");
        }
        var paths = new HashSet<String>();
        consumersBySlot = consumersBySlot.stream().map(slot -> {
            if (slot.isEmpty()) throw new IllegalArgumentException("Unreferenced timer slot");
            var copy = slot.stream().sorted().toList();
            for (var path : copy) {
                if (path.length() > 1024 || !validPath(path)
                        || !paths.add(path) || paths.size() > MAX_NODES) throw new IllegalArgumentException("Invalid timer consumer path");
            }
            return copy;
        }).toList();
    }

    static NativeTimerLayout inspect(NativeTimerCheckpoint.VerifiedArtifact artifact, Role role, Timers timers,
                                     StateTransitionController transitions) {
        return inspect(artifact, roots(artifact, role, transitions), timers);
    }

    static Map<String, IAnnotatedComponent> roots(NativeTimerCheckpoint.VerifiedArtifact artifact, Role role,
                                                 StateTransitionController transitions) {
        Objects.requireNonNull(role);
        var roots = new TreeMap<String, IAnnotatedComponent>();
        // Role.componentCount/getComponent exposes only the main tree: collect the other two explicitly.
        roots.put("main", role.getRootInstruction());
        roots.put("interaction", role.getInteractionInstruction());
        roots.put("death", role.getDeathInstruction());
        roots.putAll(NativeTransitionGraph.read(artifact, transitions).timerRoots());
        return roots;
    }

    static NativeTimerLayout inspect(NativeTimerCheckpoint.VerifiedArtifact artifact,
                                     Map<String, IAnnotatedComponent> roots, Timers timers) {
        Objects.requireNonNull(artifact);
        validateRoots(roots);
        var indices = new IdentityHashMap<Timer, Integer>();
        var consumers = new ArrayList<List<String>>();
        if (timers != null) {
            if (timers.getClass() != Timers.class || timers.getTimers() == null || timers.getTimers().length > 64) {
                throw new IllegalArgumentException("Unsupported Timers layout");
            }
            for (var timer : timers.getTimers()) {
                if (timer == null || timer.getClass() != Timer.class || indices.put((Timer)timer, indices.size()) != null) {
                    throw new IllegalArgumentException("Unknown or aliased timer slot");
                }
                consumers.add(new ArrayList<>());
            }
        }
        var walker = new Walker(indices, consumers, true, (path, node) -> { });
        new TreeMap<>(roots).forEach((name, node) -> walker.visit(name, node, 0));
        return new NativeTimerLayout(hash(walker.structure.toString()), consumers);
    }

    static String visitNodes(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots,
                             BiConsumer<String, IAnnotatedComponent> reader) {
        Objects.requireNonNull(artifact); validateRoots(roots);
        var walker = new Walker(new IdentityHashMap<>(), List.of(), false, reader);
        new TreeMap<>(roots).forEach((name, node) -> walker.visit(name, node, 0));
        return hash(walker.structure.toString());
    }

    private static void validateRoots(Map<String, IAnnotatedComponent> roots) {
        if (!roots.keySet().containsAll(Set.of("main", "interaction", "death"))
                || roots.keySet().stream().anyMatch(key -> !Set.of("main", "interaction", "death", "transition").contains(key)
                && !key.matches("transition/[0-9a-f]{8}/[0-9]+/[0-9]+/[0-9]+"))
                || (roots.size() > 3 && !roots.containsKey("transition")) || roots.size() > 2052) {
            throw new IllegalArgumentException("Incomplete/unsupported instruction roots");
        }
    }

    BsonDocument bson() {
        return new BsonDocument("GraphSha256", new BsonString(graphSha256)).append("ConsumersBySlot",
                new BsonArray(consumersBySlot.stream().map(slot -> new BsonArray(slot.stream().map(BsonString::new).toList())).toList()));
    }

    static NativeTimerLayout decode(BsonDocument doc) {
        if (!doc.keySet().equals(Set.of("GraphSha256", "ConsumersBySlot"))) throw new IllegalArgumentException("Unknown layout fields");
        return new NativeTimerLayout(doc.getString("GraphSha256").getValue(), doc.getArray("ConsumersBySlot").stream()
                .map(slot -> slot.asArray().stream().map(path -> path.asString().getValue()).toList()).toList());
    }

    private static final class Walker {
        final IdentityHashMap<Timer, Integer> indices;
        final List<List<String>> consumers;
        final Set<IAnnotatedComponent> ancestors = Collections.newSetFromMap(new IdentityHashMap<>());
        final StringBuilder structure = new StringBuilder();
        final boolean trackTimers;
        final BiConsumer<String, IAnnotatedComponent> reader;
        int nodes;
        Walker(IdentityHashMap<Timer, Integer> indices, List<List<String>> consumers, boolean trackTimers, BiConsumer<String, IAnnotatedComponent> reader) {
            this.indices = indices; this.consumers = consumers; this.trackTimers = trackTimers; this.reader = Objects.requireNonNull(reader);
        }
        void visit(String path, IAnnotatedComponent node, int depth) {
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) throw new IllegalArgumentException("Instruction graph limit exceeded");
            structure.append(path).append(':').append(node == null ? "<absent>" : node.getClass().getName()).append('\n');
            if (node == null) return;
            if (!ancestors.add(node)) throw new IllegalArgumentException("Cyclic instruction graph");
            try {
                NativeMotionState.validateNode(node); NativeRandomizedState.validateNode(node);
                reader.accept(path, node);
                Timer timer = null;
                if (trackTimers && node instanceof SensorTimer) {
                    if (node.getClass() != SensorTimer.class) throw new IllegalArgumentException("Unknown SensorTimer implementation");
                    timer = (Timer)Access.SENSOR.get(node);
                } else if (trackTimers && node instanceof ActionTimer) {
                    if (node.getClass() != ActionTimer.class) throw new IllegalArgumentException("Unknown ActionTimer implementation");
                    timer = (Timer)Access.ACTION.get(node);
                }
                if (trackTimers && (node instanceof SensorTimer || node instanceof ActionTimer)) {
                    var slot = indices.get(timer);
                    if (slot == null) throw new IllegalArgumentException("Instruction timer is absent from Timers");
                    consumers.get(slot).add(path);
                }
                if (node instanceof MotionTimer<?> timerWrapper) {
                    structure.append(path).append("#motion-child=1").append('\n');
                    visit(path + "/0", NativeMotionState.timerChild(timerWrapper), depth + 1);
                } else if (node instanceof IAnnotatedComponentCollection collection) {
                    int count = collection.componentCount();
                    if (count < 0 || count > MAX_NODES) throw new IllegalArgumentException("Invalid instruction child count");
                    structure.append(path).append("#children=").append(count).append('\n');
                    for (int i = 0; i < count; i++) visit(path + "/" + i, collection.getComponent(i), depth + 1);
                }
            } finally { ancestors.remove(node); }
        }
    }

    private static final class Access {
        static final VarHandle SENSOR = timerField(SensorTimer.class), ACTION = timerField(ActionTimer.class);
        private static VarHandle timerField(Class<?> type) {
            if (!type.getProtectionDomain().getCodeSource().getLocation().equals(Timer.class.getProtectionDomain().getCodeSource().getLocation())) {
                throw new IllegalStateException("Mixed native timer artifacts");
            }
            try { return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "timer", Timer.class); }
            catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
        }
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static boolean validPath(String path) {
        return path.matches("(main|interaction|death)(/[0-9]+)*")
                || path.matches("transition/[0-9a-f]{8}/[0-9]+/[0-9]+/[0-9]+(/[0-9]+)*");
    }
}
