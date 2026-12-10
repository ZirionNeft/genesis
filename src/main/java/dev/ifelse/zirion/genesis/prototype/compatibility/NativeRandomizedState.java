package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.common.map.IWeightedMap;
import com.hypixel.hytale.common.map.WeightedMap;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.instructions.InstructionRandomized;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Selected weighted instruction and remaining time. Native maps/holders stay on the target; no selection or execution. */
final class NativeRandomizedState {
    private static final int MAX_NODES = 1024, MAX_PATHS = 4096;
    static final String RANDOMIZED = InstructionRandomized.class.getName(), MAP = WeightedMap.class.getName(), SINGLETON = MAP + "$SingletonWeightedMap";
    private NativeRandomizedState() { }

    record Reference(String type, List<String> paths) {
        Reference {
            paths = List.copyOf(paths);
            if (type == null || !Set.of(Instruction.class.getName(), RANDOMIZED).contains(type) || paths.isEmpty() || paths.size() > MAX_PATHS
                    || new HashSet<>(paths).size() != paths.size() || paths.stream().anyMatch(p -> p == null || p.length() > 1024
                    || !p.matches("(main|interaction|death|transition)(/[0-9a-f]+)*"))) throw new IllegalArgumentException("Invalid randomized instruction reference");
        }
    }
    record Choice(Reference instruction, double weight, double mapWeight) {
        Choice {
            Objects.requireNonNull(instruction);
            if (!Double.isFinite(weight) || weight <= 0 || !Double.isFinite(mapWeight) || mapWeight <= 0) throw new IllegalArgumentException("Invalid instruction weight");
        }
    }
    record Binding(Reference owner, boolean resetOnStateChange, double minimum, double maximum, String mapType, List<Choice> choices) {
        Binding {
            choices = List.copyOf(choices);
            if (!owner.type.equals(RANDOMIZED) || !Double.isFinite(minimum) || !Double.isFinite(maximum) || minimum <= 0 || maximum < minimum
                    || choices.size() > MAX_NODES || !Objects.equals(mapType, choices.size() < 2 ? SINGLETON : MAP)) throw new IllegalArgumentException("Invalid randomized binding");
            double sum = 0;
            for (int i = 0; i < choices.size(); i++) {
                var choice = choices.get(i); sum += choice.mapWeight;
                if (Double.compare(choice.mapWeight, choices.size() == 1 ? 1 : choice.weight) != 0) throw new IllegalArgumentException("Weighted map/declared weight conflict");
                for (var path : owner.paths) {
                    if (!choice.instruction.paths.contains(path + "/" + (i + 1))) throw new IllegalArgumentException("Missing weighted child path");
                }
            }
            if (!Double.isFinite(sum)) throw new IllegalArgumentException("Weighted map sum overflow");
        }
    }
    record Memory(int selected, double timeout) {
        Memory {
            if (selected < -1 || !Double.isFinite(timeout) || timeout < 0) throw new IllegalArgumentException("Invalid randomized memory");
        }
    }
    record Snapshot(String graph, List<Binding> bindings, List<Memory> memory) {
        Snapshot {
            bindings = List.copyOf(bindings); memory = List.copyOf(memory);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || bindings.size() > MAX_NODES || bindings.size() != memory.size()) throw new IllegalArgumentException("Invalid randomized snapshot");
            var owners = new HashSet<String>(); var references = new HashMap<String, Reference>(); int choices = 0;
            for (int i = 0; i < bindings.size(); i++) {
                var binding = bindings.get(i); var value = memory.get(i); choices += binding.choices.size();
                if (!binding.owner.paths.stream().allMatch(owners::add) || value.selected >= binding.choices.size() || value.timeout > binding.maximum
                        || (binding.choices.isEmpty() && value.timeout != 0)) throw new IllegalArgumentException("Randomized pointer/time/binding conflict");
                addReference(references, binding.owner);
                for (var choice : binding.choices) addReference(references, choice.instruction);
            }
            if (references.size() > MAX_PATHS || choices > MAX_PATHS) throw new IllegalArgumentException("Randomized path/choice bounds");
        }
        Runnable prepareRestore(View target) {
            if (!graph.equals(target.snapshot.graph) || !bindings.equals(target.snapshot.bindings)) throw new IllegalArgumentException("Randomized weight/range/reset/path/alias binding changed");
            return () -> {
                for (int i = 0; i < memory.size(); i++) {
                    var value = memory.get(i);
                    Access.CURRENT.set(target.objects.get(i), value.selected < 0 ? null : target.holders.get(i).get(value.selected));
                    Access.TIMEOUT.set(target.objects.get(i), value.timeout);
                }
            };
        }
        BsonDocument bson() {
            var entries = new ArrayList<BsonValue>();
            for (int i = 0; i < bindings.size(); i++) {
                var b = bindings.get(i); var m = memory.get(i);
                entries.add(new BsonDocument("Owner", reference(b.owner)).append("ResetOnStateChange", BsonBoolean.valueOf(b.resetOnStateChange))
                        .append("Minimum", new BsonDouble(b.minimum)).append("Maximum", new BsonDouble(b.maximum)).append("MapType", new BsonString(b.mapType))
                        .append("Choices", new BsonArray(b.choices.stream().map(c -> new BsonDocument("Instruction", reference(c.instruction))
                                .append("Weight", new BsonDouble(c.weight)).append("MapWeight", new BsonDouble(c.mapWeight))).toList()))
                        .append("Selected", new BsonInt32(m.selected)).append("Timeout", new BsonDouble(m.timeout)));
            }
            return new BsonDocument("Graph", new BsonString(graph)).append("Entries", new BsonArray(entries));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Graph", "Entries");
            if (doc.getArray("Entries").size() > MAX_NODES) throw new IllegalArgumentException("Randomized payload bounds");
            var bindings = new ArrayList<Binding>(); var memory = new ArrayList<Memory>();
            for (var value : doc.getArray("Entries")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Owner", "ResetOnStateChange", "Minimum", "Maximum", "MapType", "Choices", "Selected", "Timeout");
                if (e.getArray("Choices").size() > MAX_NODES) throw new IllegalArgumentException("Weighted child bounds");
                var choices = e.getArray("Choices").stream().map(v -> {
                    var c = v.asDocument(); NativeTransitionGraph.keys(c, "Instruction", "Weight", "MapWeight");
                    return new Choice(reference(c.getDocument("Instruction")), c.getDouble("Weight").getValue(), c.getDouble("MapWeight").getValue());
                }).toList();
                bindings.add(new Binding(reference(e.getDocument("Owner")), e.getBoolean("ResetOnStateChange").getValue(), e.getDouble("Minimum").getValue(),
                        e.getDouble("Maximum").getValue(), e.getString("MapType").getValue(), choices));
                memory.add(new Memory(e.getInt32("Selected").getValue(), e.getDouble("Timeout").getValue()));
            }
            return new Snapshot(doc.getString("Graph").getValue(), bindings, memory);
        }
    }
    record View(Snapshot snapshot, List<InstructionRandomized> objects, List<List<Object>> holders) { }

    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots) {
        var nodes = new ArrayList<InstructionRandomized>(); var paths = new IdentityHashMap<IAnnotatedComponent, List<String>>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<IAnnotatedComponent, Boolean>());
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            paths.computeIfAbsent(node, ignored -> new ArrayList<>()).add(path);
            if (node instanceof InstructionRandomized randomized && seen.add(node)) {
                if (nodes.size() >= MAX_NODES) throw new IllegalArgumentException("Randomized node bounds");
                nodes.add(randomized);
            }
        });
        var bindings = new ArrayList<Binding>(); var memory = new ArrayList<Memory>(); var targetHolders = new ArrayList<List<Object>>();
        for (var node : nodes) {
            var list = (Instruction[])Access.LIST.get(node);
            if (list == null || list.length > MAX_NODES) throw new IllegalArgumentException("Invalid weighted instruction list");
            var map = (IWeightedMap<?>)Access.MAP.get(node);
            if (map == null || !(map.getClass() == WeightedMap.class || map.getClass().getName().equals(SINGLETON))) throw new IllegalArgumentException("Unknown weighted map implementation");
            sameArtifact(map.getClass());
            if (map.size() != list.length) throw new IllegalArgumentException("Weighted map/list count conflict");
            var holders = new ArrayList<Object>(); var weights = new ArrayList<Double>();
            map.forEachEntry((holder, weight) -> { holders.add(holder); weights.add(weight); });
            if (holders.size() != list.length) throw new IllegalArgumentException("Weighted map entry conflict");
            var holderIds = new IdentityHashMap<Object, Integer>(); var choices = new ArrayList<Choice>();
            for (int i = 0; i < holders.size(); i++) {
                Object holder = holders.get(i);
                if (holder == null || holder.getClass() != Access.HOLDER || holderIds.put(holder, i) != null) throw new IllegalArgumentException("Unknown/duplicate instruction holder");
                var child = (Instruction)Access.HELD.get(holder);
                if (child == null || child != list[i]) throw new IllegalArgumentException("Weighted holder/list order conflict");
                validateNode(child); choices.add(new Choice(reference(child, paths), child.getWeight(), weights.get(i)));
            }
            Object current = Access.CURRENT.get(node); Integer selected = current == null ? Integer.valueOf(-1) : holderIds.get(current);
            if (selected == null) throw new IllegalArgumentException("Unbound selected instruction holder");
            bindings.add(new Binding(reference(node, paths), (boolean)Access.RESET.get(node), (double)Access.MINIMUM.get(node), (double)Access.MAXIMUM.get(node), map.getClass().getName(), choices));
            memory.add(new Memory(selected, (double)Access.TIMEOUT.get(node))); targetHolders.add(List.copyOf(holders));
        }
        return new View(new Snapshot(graph, bindings, memory), List.copyOf(nodes), List.copyOf(targetHolders));
    }
    static void validateNode(IAnnotatedComponent node) {
        if (node instanceof Instruction) {
            sameArtifact(node.getClass());
            if (node.getClass() != Instruction.class && node.getClass() != InstructionRandomized.class) throw new IllegalArgumentException("Unknown instruction implementation");
        }
    }
    static void seedFixture(View target) {
        var memory = target.snapshot.bindings.stream().map(b -> new Memory(b.choices.isEmpty() ? -1 : Math.min(1, b.choices.size() - 1), b.choices.isEmpty() ? 0 : b.maximum / 2)).toList();
        new Snapshot(target.snapshot.graph, target.snapshot.bindings, memory).prepareRestore(target).run();
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.CURRENT); Objects.requireNonNull(Access.HELD); }
        catch (RuntimeException | LinkageError failure) { throw new IOException("Native randomized access unavailable", failure); }
    }
    private static void addReference(Map<String, Reference> paths, Reference reference) {
        for (var path : reference.paths) {
            var previous = paths.putIfAbsent(path, reference);
            if (previous != null && !previous.equals(reference)) throw new IllegalArgumentException("Randomized instruction alias conflict");
        }
    }
    private static Reference reference(IAnnotatedComponent node, IdentityHashMap<IAnnotatedComponent, List<String>> paths) {
        return new Reference(node.getClass().getName(), Objects.requireNonNull(paths.get(node)));
    }
    private static BsonDocument reference(Reference r) { return new BsonDocument("Type", new BsonString(r.type)).append("Paths", new BsonArray(r.paths.stream().map(BsonString::new).toList())); }
    private static Reference reference(BsonDocument doc) {
        NativeTransitionGraph.keys(doc, "Type", "Paths");
        if (doc.getArray("Paths").size() > MAX_PATHS) throw new IllegalArgumentException("Randomized reference bounds");
        return new Reference(doc.getString("Type").getValue(), doc.getArray("Paths").stream().map(v -> v.asString().getValue()).toList());
    }
    private static void sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !source.getLocation().equals(com.hypixel.hytale.server.npc.util.Timer.class.getProtectionDomain().getCodeSource().getLocation())) throw new IllegalArgumentException("Foreign randomized implementation");
    }
    private static VarHandle field(Class<?> owner, String name, Class<?> type) {
        sameArtifact(owner);
        try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static Class<?> holderType() {
        try { return Class.forName(RANDOMIZED + "$InstructionHolder", false, InstructionRandomized.class.getClassLoader()); }
        catch (ClassNotFoundException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static final class Access {
        static final Class<?> HOLDER = holderType();
        static final VarHandle LIST = field(Instruction.class, "instructionList", Instruction[].class), MAP = field(InstructionRandomized.class, "weightedInstructionMap", IWeightedMap.class),
                RESET = field(InstructionRandomized.class, "resetOnStateChange", boolean.class), MINIMUM = field(InstructionRandomized.class, "minExecuteTime", double.class),
                MAXIMUM = field(InstructionRandomized.class, "maxExecuteTime", double.class), CURRENT = field(InstructionRandomized.class, "current", HOLDER),
                TIMEOUT = field(InstructionRandomized.class, "timeout", double.class), HELD = field(HOLDER, "instruction", Instruction.class);
    }
}
