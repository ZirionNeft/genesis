package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.corecomponents.timer.*;
import com.hypixel.hytale.server.npc.corecomponents.utility.*;
import com.hypixel.hytale.server.npc.instructions.BodyMotion;
import com.hypixel.hytale.server.npc.instructions.HeadMotion;
import com.hypixel.hytale.server.npc.instructions.Motion;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Selected Timer/Sequence motion memory; never activates a motion, samples RNG or copies controller state. */
final class NativeMotionState {
    private static final int MAX_NODES = 1024, MAX_PATHS = 4096;
    private NativeMotionState() { }

    record Reference(String type, List<String> paths) {
        Reference {
            paths = List.copyOf(paths);
            if (type == null || type.length() > 512 || !type.matches("[A-Za-z0-9_.$]+") || paths.isEmpty() || paths.size() > MAX_PATHS
                    || new HashSet<>(paths).size() != paths.size() || paths.stream().anyMatch(p -> !validPath(p))) throw new IllegalArgumentException("Invalid motion reference");
        }
    }
    record TimerBinding(Reference owner, double minimum, double maximum, Reference child) {
        TimerBinding {
            Objects.requireNonNull(owner); Objects.requireNonNull(child);
            if (!Set.of(BodyMotionTimer.class.getName(), HeadMotionTimer.class.getName()).contains(owner.type)
                    || !Double.isFinite(minimum) || !Double.isFinite(maximum) || minimum < 0 || maximum < minimum) throw new IllegalArgumentException("Invalid motion timer binding");
            for (var path : owner.paths) {
                if (!child.paths.contains(path + "/0")) throw new IllegalArgumentException("Missing timer child path");
            }
        }
    }
    record TimerMemory(double activeTime, double timeToLive) {
        TimerMemory {
            if (!Double.isFinite(activeTime) || !Double.isFinite(timeToLive) || activeTime < 0 || timeToLive < 0) throw new IllegalArgumentException("Invalid motion timer memory");
        }
    }
    record SequenceBinding(Reference owner, boolean looped, boolean restartOnActivate, List<Reference> steps) {
        SequenceBinding {
            Objects.requireNonNull(owner); steps = List.copyOf(steps);
            if (!Set.of(BodyMotionSequence.class.getName(), HeadMotionSequence.class.getName()).contains(owner.type) || steps.size() > MAX_NODES) {
                throw new IllegalArgumentException("Invalid motion sequence binding");
            }
            for (int i = 0; i < steps.size(); i++) {
                for (var path : owner.paths) {
                    if (!steps.get(i).paths.contains(path + "/" + i)) throw new IllegalArgumentException("Missing sequence step path");
                }
            }
        }
    }
    record SequenceMemory(int index, boolean finished, int activeStep) { }
    record Snapshot(String graph, List<TimerBinding> timers, List<TimerMemory> timerMemory,
                    List<SequenceBinding> sequences, List<SequenceMemory> sequenceMemory) {
        Snapshot {
            timers = List.copyOf(timers); timerMemory = List.copyOf(timerMemory); sequences = List.copyOf(sequences); sequenceMemory = List.copyOf(sequenceMemory);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || timers.size() + sequences.size() > MAX_NODES
                    || timers.size() != timerMemory.size() || sequences.size() != sequenceMemory.size()) throw new IllegalArgumentException("Invalid motion snapshot");
            var owners = new HashSet<String>(); var references = new HashSet<Reference>(); int steps = 0;
            for (int i = 0; i < timers.size(); i++) {
                var binding = timers.get(i); var value = timerMemory.get(i); references.add(binding.owner); references.add(binding.child);
                if (!binding.owner.paths.stream().allMatch(owners::add) || value.timeToLive > binding.maximum
                        || (value.timeToLive == 0 && value.activeTime != 0)
                        || (value.timeToLive < binding.minimum && (value.timeToLive != 0 || value.activeTime != 0))) {
                    throw new IllegalArgumentException("Motion timer binding/memory conflict");
                }
            }
            for (int i = 0; i < sequences.size(); i++) {
                var binding = sequences.get(i); var value = sequenceMemory.get(i); references.add(binding.owner); references.addAll(binding.steps); steps += binding.steps.size();
                int count = binding.steps.size();
                if (!binding.owner.paths.stream().allMatch(owners::add) || value.index < 0 || value.index >= Math.max(1, count)
                        || value.activeStep < -1 || value.activeStep >= count || (value.finished && value.activeStep != -1)
                        || (count == 0 && value.finished)
                        || (value.activeStep >= 0 && binding.steps.indexOf(binding.steps.get(value.activeStep)) != value.activeStep)) {
                    throw new IllegalArgumentException("Invalid motion sequence cursor/pointer");
                }
            }
            // Each path has one identity/class, even when shared by several wrapper/step references.
            var paths = new HashMap<String, Reference>();
            for (var reference : references) {
                for (var path : reference.paths) {
                    var previous = paths.putIfAbsent(path, reference);
                    if (previous != null && !previous.equals(reference)) throw new IllegalArgumentException("Conflicting motion aliases");
                }
            }
            if (paths.size() > MAX_PATHS || steps > MAX_PATHS) throw new IllegalArgumentException("Motion path/step bounds");
        }
        Runnable prepareRestore(View target) {
            if (!graph.equals(target.snapshot.graph) || !timers.equals(target.snapshot.timers) || !sequences.equals(target.snapshot.sequences)) {
                throw new IllegalArgumentException("Motion range/flags/steps/path/alias binding changed");
            }
            return () -> {
                for (int i = 0; i < timerMemory.size(); i++) {
                    var value = timerMemory.get(i); Access.ELAPSED.set(target.timers.get(i), value.activeTime); Access.TTL.set(target.timers.get(i), value.timeToLive);
                }
                for (int i = 0; i < sequenceMemory.size(); i++) {
                    var value = sequenceMemory.get(i); var sequence = target.sequences.get(i);
                    Access.INDEX.set(sequence, value.index); Access.FINISHED.set(sequence, value.finished);
                    Access.ACTIVE.set(sequence, value.activeStep < 0 ? null : target.steps.get(i).get(value.activeStep));
                }
            };
        }
        BsonDocument bson() {
            var timerValues = new ArrayList<BsonValue>(); var sequenceValues = new ArrayList<BsonValue>();
            for (int i = 0; i < timers.size(); i++) {
                var b = timers.get(i); var m = timerMemory.get(i);
                timerValues.add(new BsonDocument("Owner", reference(b.owner)).append("Minimum", new BsonDouble(b.minimum)).append("Maximum", new BsonDouble(b.maximum))
                        .append("Child", reference(b.child)).append("ActiveTime", new BsonDouble(m.activeTime)).append("TimeToLive", new BsonDouble(m.timeToLive)));
            }
            for (int i = 0; i < sequences.size(); i++) {
                var b = sequences.get(i); var m = sequenceMemory.get(i);
                sequenceValues.add(new BsonDocument("Owner", reference(b.owner)).append("Looped", BsonBoolean.valueOf(b.looped)).append("RestartOnActivate", BsonBoolean.valueOf(b.restartOnActivate))
                        .append("Steps", new BsonArray(b.steps.stream().map(NativeMotionState::reference).toList())).append("Index", new BsonInt32(m.index))
                        .append("Finished", BsonBoolean.valueOf(m.finished)).append("ActiveStep", new BsonInt32(m.activeStep)));
            }
            return new BsonDocument("Graph", new BsonString(graph)).append("Timers", new BsonArray(timerValues)).append("Sequences", new BsonArray(sequenceValues));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Graph", "Timers", "Sequences");
            if (doc.getArray("Timers").size() + doc.getArray("Sequences").size() > MAX_NODES) throw new IllegalArgumentException("Motion payload bounds");
            var timers = new ArrayList<TimerBinding>(); var timerMemory = new ArrayList<TimerMemory>();
            for (var value : doc.getArray("Timers")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Owner", "Minimum", "Maximum", "Child", "ActiveTime", "TimeToLive");
                timers.add(new TimerBinding(reference(e.getDocument("Owner")), e.getDouble("Minimum").getValue(), e.getDouble("Maximum").getValue(), reference(e.getDocument("Child"))));
                timerMemory.add(new TimerMemory(e.getDouble("ActiveTime").getValue(), e.getDouble("TimeToLive").getValue()));
            }
            var sequences = new ArrayList<SequenceBinding>(); var sequenceMemory = new ArrayList<SequenceMemory>();
            for (var value : doc.getArray("Sequences")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Owner", "Looped", "RestartOnActivate", "Steps", "Index", "Finished", "ActiveStep");
                if (e.getArray("Steps").size() > MAX_NODES) throw new IllegalArgumentException("Motion step bounds");
                sequences.add(new SequenceBinding(reference(e.getDocument("Owner")), e.getBoolean("Looped").getValue(), e.getBoolean("RestartOnActivate").getValue(),
                        e.getArray("Steps").stream().map(v -> reference(v.asDocument())).toList()));
                sequenceMemory.add(new SequenceMemory(e.getInt32("Index").getValue(), e.getBoolean("Finished").getValue(), e.getInt32("ActiveStep").getValue()));
            }
            return new Snapshot(doc.getString("Graph").getValue(), timers, timerMemory, sequences, sequenceMemory);
        }
    }
    record View(Snapshot snapshot, List<MotionTimer<?>> timers, List<MotionSequence<?>> sequences, List<List<Motion>> steps) { }

    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots) {
        var timers = new ArrayList<MotionTimer<?>>(); var sequences = new ArrayList<MotionSequence<?>>();
        var paths = new IdentityHashMap<IAnnotatedComponent, List<String>>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<IAnnotatedComponent, Boolean>());
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            paths.computeIfAbsent(node, ignored -> new ArrayList<>()).add(path);
            if (node instanceof MotionTimer<?> timer && seen.add(timer)) timers.add(timer);
            if (node instanceof MotionSequence<?> sequence) {
                if (node.getClass() != BodyMotionSequence.class && node.getClass() != HeadMotionSequence.class) throw new IllegalArgumentException("Unknown motion sequence");
                if (seen.add(sequence)) sequences.add(sequence);
            }
            if (timers.size() + sequences.size() > MAX_NODES) throw new IllegalArgumentException("Motion node bounds");
        });
        var timerBindings = new ArrayList<TimerBinding>(); var timerMemory = new ArrayList<TimerMemory>();
        for (var timer : timers) {
            var child = timerChild(timer);
            timerBindings.add(new TimerBinding(reference(timer, paths), (double)Access.MINIMUM.get(timer), (double)Access.MAXIMUM.get(timer), reference(child, paths)));
            timerMemory.add(new TimerMemory((double)Access.ELAPSED.get(timer), (double)Access.TTL.get(timer)));
        }
        var bindings = new ArrayList<SequenceBinding>(); var memory = new ArrayList<SequenceMemory>(); var targetSteps = new ArrayList<List<Motion>>();
        for (var sequence : sequences) {
            var array = (Motion[])Access.STEPS.get(sequence); var steps = new ArrayList<Motion>(); var references = new ArrayList<Reference>();
            if (array == null || array.length > MAX_NODES) throw new IllegalArgumentException("Invalid motion steps");
            for (var child : array) { requireCategory(sequence, child); steps.add(child); references.add(reference(child, paths)); }
            var active = (Motion)Access.ACTIVE.get(sequence); int activeStep = -1;
            if (active != null) {
                for (int i = 0; i < steps.size(); i++) {
                    if (steps.get(i) == active) { activeStep = i; break; }
                }
                if (activeStep < 0) throw new IllegalArgumentException("Unbound active motion");
            }
            bindings.add(new SequenceBinding(reference(sequence, paths), (boolean)Access.LOOPED.get(sequence), (boolean)Access.RESTART.get(sequence), references));
            memory.add(new SequenceMemory((int)Access.INDEX.get(sequence), (boolean)Access.FINISHED.get(sequence), activeStep)); targetSteps.add(List.copyOf(steps));
        }
        return new View(new Snapshot(graph, timerBindings, timerMemory, bindings, memory), List.copyOf(timers), List.copyOf(sequences), List.copyOf(targetSteps));
    }
    // Native MotionTimer does not implement IAnnotatedComponentCollection: the common bounded walker must follow this known edge explicitly.
    static void validateNode(IAnnotatedComponent node) {
        if (node instanceof Motion) sameArtifact(node.getClass());
        if (node instanceof MotionSequence<?> && node.getClass() != BodyMotionSequence.class && node.getClass() != HeadMotionSequence.class) {
            throw new IllegalArgumentException("Unknown motion sequence");
        }
    }
    static Motion timerChild(MotionTimer<?> timer) {
        if (timer.getClass() != BodyMotionTimer.class && timer.getClass() != HeadMotionTimer.class) throw new IllegalArgumentException("Unknown motion timer");
        var child = (Motion)Access.CHILD.get(timer); requireCategory(timer, child); return child;
    }
    static void seedFixture(View target) {
        var times = target.snapshot.timers.stream().map(b -> new TimerMemory(b.maximum / 2, b.maximum)).toList();
        var positions = target.snapshot.sequences.stream().map(b -> {
            int index = Math.min(1, Math.max(0, b.steps.size() - 1));
            int active = b.steps.isEmpty() ? -1 : b.steps.indexOf(b.steps.get(index));
            return new SequenceMemory(index, false, active);
        }).toList();
        new Snapshot(target.snapshot.graph, target.snapshot.timers, times, target.snapshot.sequences, positions).prepareRestore(target).run();
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.CHILD); Objects.requireNonNull(Access.ACTIVE); }
        catch (RuntimeException | LinkageError failure) { throw new IOException("Native motion access unavailable", failure); }
    }
    private static void requireCategory(Object owner, Motion child) {
        if (child == null || (owner instanceof BodyMotion && !(child instanceof BodyMotion)) || (owner instanceof HeadMotion && !(child instanceof HeadMotion))) {
            throw new IllegalArgumentException("Unknown/null motion child category");
        }
        sameArtifact(child.getClass());
    }
    private static Reference reference(IAnnotatedComponent node, IdentityHashMap<IAnnotatedComponent, List<String>> paths) {
        sameArtifact(node.getClass()); return new Reference(node.getClass().getName(), Objects.requireNonNull(paths.get(node)));
    }
    private static BsonDocument reference(Reference r) { return new BsonDocument("Type", new BsonString(r.type)).append("Paths", new BsonArray(r.paths.stream().map(BsonString::new).toList())); }
    private static Reference reference(BsonDocument doc) {
        NativeTransitionGraph.keys(doc, "Type", "Paths");
        if (doc.getArray("Paths").size() > MAX_PATHS) throw new IllegalArgumentException("Motion reference bounds");
        return new Reference(doc.getString("Type").getValue(), doc.getArray("Paths").stream().map(v -> v.asString().getValue()).toList());
    }
    private static boolean validPath(String path) { return path != null && path.length() <= 1024 && path.matches("(main|interaction|death|transition)(/[0-9a-f]+)*"); }
    private static void sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !source.getLocation().equals(com.hypixel.hytale.server.npc.util.Timer.class.getProtectionDomain().getCodeSource().getLocation())) throw new IllegalArgumentException("Foreign motion implementation");
    }
    private static VarHandle field(Class<?> owner, String name, Class<?> type) {
        sameArtifact(owner);
        try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static final class Access {
        static final VarHandle CHILD = field(MotionTimer.class, "motion", Motion.class), MINIMUM = field(MotionTimer.class, "atLeastSeconds", double.class),
                MAXIMUM = field(MotionTimer.class, "atMostSeconds", double.class), ELAPSED = field(MotionTimer.class, "activeTime", double.class), TTL = field(MotionTimer.class, "timeToLive", double.class),
                STEPS = field(MotionSequence.class, "steps", Motion[].class), INDEX = field(MotionSequence.class, "index", int.class), FINISHED = field(MotionSequence.class, "finished", boolean.class),
                ACTIVE = field(MotionSequence.class, "activeMotion", Motion.class), LOOPED = field(MotionSequence.class, "looped", boolean.class), RESTART = field(MotionSequence.class, "restartOnActivate", boolean.class);
    }
}
