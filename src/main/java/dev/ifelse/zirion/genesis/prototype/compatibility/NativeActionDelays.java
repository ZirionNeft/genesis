package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.corecomponents.ActionWithDelay;
import com.hypixel.hytale.server.npc.corecomponents.utility.ActionTimeout;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.IComponentExecutionControl;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Selected native Timeout memory and its EntitySupport delay registrations. No RNG, actions or time compensation. */
final class NativeActionDelays {
    private static final int MAX_ACTIONS = 1024, MAX_PATHS = 4096;
    private NativeActionDelays() { }

    record Binding(String type, List<String> paths, double minimum, double maximum, boolean after,
                   String childType, List<String> childPaths) {
        Binding {
            paths = List.copyOf(paths); childPaths = List.copyOf(childPaths);
            if (!ActionTimeout.class.getName().equals(type) || paths.isEmpty() || paths.size() > MAX_PATHS || childPaths.size() > MAX_PATHS
                    || !Double.isFinite(minimum) || !Double.isFinite(maximum) || minimum < 0 || maximum < minimum
                    || childType == null || childType.length() > 512 || (!childType.isEmpty() && !childType.matches("[A-Za-z0-9_.$]+"))
                    || childType.isEmpty() != childPaths.isEmpty()) throw new IllegalArgumentException("Invalid delay binding");
            var unique = new HashSet<String>();
            for (var path : paths) {
                if (!validPath(path) || !unique.add(path)) throw new IllegalArgumentException("Invalid delay paths");
            }
            unique.clear();
            for (var path : childPaths) {
                if (!validPath(path) || !unique.add(path)) throw new IllegalArgumentException("Invalid delay child paths");
            }
            if (!childType.isEmpty()) {
                for (var path : paths) {
                    if (!childPaths.contains(path + "/0")) {
                        throw new IllegalArgumentException("Missing wrapped-action path");
                    }
                }
            }
        }
    }
    record Memory(double remaining, boolean delaying) {
        Memory {
            if (!Double.isFinite(remaining) || (delaying && remaining <= 0)) throw new IllegalArgumentException("Invalid delay memory");
        }
    }
    record Snapshot(String graph, List<Binding> bindings, List<Memory> memory, List<Integer> registered) {
        Snapshot {
            bindings = List.copyOf(bindings); memory = List.copyOf(memory); registered = List.copyOf(registered);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || bindings.size() > MAX_ACTIONS || bindings.size() != memory.size()
                    || registered.size() > bindings.size()) throw new IllegalArgumentException("Invalid delay snapshot");
            var paths = new HashSet<String>(); int childPaths = 0;
            for (int i = 0; i < bindings.size(); i++) {
                var binding = bindings.get(i); childPaths += binding.childPaths.size();
                if (!binding.paths.stream().allMatch(paths::add) || paths.size() > MAX_PATHS || childPaths > MAX_PATHS
                        || memory.get(i).remaining > binding.maximum) throw new IllegalArgumentException("Delay bounds/path conflict");
            }
            var ids = new HashSet<Integer>();
            for (int id : registered) {
                if (id < 0 || id >= bindings.size() || !ids.add(id)) throw new IllegalArgumentException("Unknown/duplicate delay registration");
            }
            for (int i = 0; i < memory.size(); i++) {
                if (memory.get(i).delaying && !ids.contains(i)) {
                    throw new IllegalArgumentException("Active delay missing EntitySupport registration");
                }
            }
        }
        Runnable prepareRestore(View target) {
            if (!graph.equals(target.snapshot.graph) || !bindings.equals(target.snapshot.bindings)) {
                throw new IllegalArgumentException("Delay range/wrapper/path/alias binding changed");
            }
            return () -> {
                for (int i = 0; i < memory.size(); i++) {
                    Access.DELAY.set(target.actions.get(i), memory.get(i).remaining);
                    Access.DELAYING.set(target.actions.get(i), memory.get(i).delaying);
                }
                // Rebind validated IDs to target objects, retaining the existing native list and its order.
                target.registry.clear();
                for (int id : registered) target.registry.add(target.actions.get(id));
            };
        }
        BsonDocument bson() {
            var entries = new ArrayList<BsonValue>();
            for (int i = 0; i < bindings.size(); i++) {
                var b = bindings.get(i); var m = memory.get(i);
                entries.add(new BsonDocument("Type", new BsonString(b.type)).append("Paths", strings(b.paths))
                        .append("Minimum", new BsonDouble(b.minimum)).append("Maximum", new BsonDouble(b.maximum)).append("After", BsonBoolean.valueOf(b.after))
                        .append("ChildType", new BsonString(b.childType)).append("ChildPaths", strings(b.childPaths))
                        .append("Remaining", new BsonDouble(m.remaining)).append("Delaying", BsonBoolean.valueOf(m.delaying)));
            }
            return new BsonDocument("Graph", new BsonString(graph)).append("Entries", new BsonArray(entries))
                    .append("Registered", new BsonArray(registered.stream().map(BsonInt32::new).toList()));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Graph", "Entries", "Registered");
            if (doc.getArray("Entries").size() > MAX_ACTIONS || doc.getArray("Registered").size() > MAX_ACTIONS) throw new IllegalArgumentException("Delay payload bounds");
            var bindings = new ArrayList<Binding>(); var memory = new ArrayList<Memory>();
            for (var value : doc.getArray("Entries")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Type", "Paths", "Minimum", "Maximum", "After", "ChildType", "ChildPaths", "Remaining", "Delaying");
                bindings.add(new Binding(e.getString("Type").getValue(), strings(e.getArray("Paths")), e.getDouble("Minimum").getValue(), e.getDouble("Maximum").getValue(),
                        e.getBoolean("After").getValue(), e.getString("ChildType").getValue(), strings(e.getArray("ChildPaths"))));
                memory.add(new Memory(e.getDouble("Remaining").getValue(), e.getBoolean("Delaying").getValue()));
            }
            return new Snapshot(doc.getString("Graph").getValue(), bindings, memory, doc.getArray("Registered").stream().map(v -> v.asInt32().getValue()).toList());
        }
    }
    record View(Snapshot snapshot, List<ActionTimeout> actions, List<IComponentExecutionControl> registry) { }

    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots, EntitySupport support) {
        Objects.requireNonNull(artifact);
        if (support == null || support.getClass() != EntitySupport.class) throw new IllegalArgumentException("Unknown delay EntitySupport");
        var actions = new ArrayList<ActionTimeout>(); var ids = new IdentityHashMap<ActionWithDelay, Integer>();
        var allPaths = new IdentityHashMap<IAnnotatedComponent, List<String>>();
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            allPaths.computeIfAbsent(node, ignored -> new ArrayList<>()).add(path);
            if (node instanceof ActionWithDelay delayed) {
                if (node.getClass() != ActionTimeout.class) throw new IllegalArgumentException("Unknown delayed-action implementation");
                if (!ids.containsKey(delayed)) {
                    if (actions.size() >= MAX_ACTIONS) throw new IllegalArgumentException("Delay action limit");
                    ids.put(delayed, actions.size()); actions.add((ActionTimeout)delayed);
                }
            }
        });
        var bindings = new ArrayList<Binding>(); var memory = new ArrayList<Memory>();
        for (var action : actions) {
            var range = (double[])Access.RANGE.get(action);
            if (range == null || range.length != 2) throw new IllegalArgumentException("Invalid delay range");
            var child = (IAnnotatedComponent)Access.CHILD.get(action);
            if (child != null) sameArtifact(child.getClass());
            bindings.add(new Binding(action.getClass().getName(), allPaths.get(action), range[0], range[1], (boolean)Access.AFTER.get(action),
                    child == null ? "" : child.getClass().getName(), child == null ? List.of() : Objects.requireNonNull(allPaths.get(child))));
            memory.add(new Memory((double)Access.DELAY.get(action), (boolean)Access.DELAYING.get(action)));
        }
        var registry = registry(support);
        if (registry.size() > MAX_ACTIONS) throw new IllegalArgumentException("Delay registry limit");
        var registered = new ArrayList<Integer>();
        for (var control : registry) {
            Integer id = ids.get(control);
            if (id == null) throw new IllegalArgumentException("Foreign/unbound delay registration");
            registered.add(id);
        }
        return new View(new Snapshot(graph, bindings, memory, registered), List.copyOf(actions), registry);
    }
    static void seedFixture(View view) {
        var values = new ArrayList<Memory>(); var registered = new ArrayList<Integer>();
        for (int i = 0; i < view.snapshot.bindings.size(); i++) {
            double remaining = view.snapshot.bindings.get(i).maximum;
            boolean delaying = remaining > 0 && i % 2 == 0;
            values.add(new Memory(remaining, delaying)); if (delaying) registered.add(i);
        }
        new Snapshot(view.snapshot.graph, view.snapshot.bindings, values, registered).prepareRestore(view).run();
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.DELAY); Objects.requireNonNull(Access.REGISTERED); }
        catch (RuntimeException | LinkageError failure) { throw new IOException("Native delay access unavailable", failure); }
    }
    @SuppressWarnings("unchecked") private static List<IComponentExecutionControl> registry(EntitySupport support) { return (List<IComponentExecutionControl>)Access.REGISTERED.get(support); }
    private static BsonArray strings(List<String> values) { return new BsonArray(values.stream().map(BsonString::new).toList()); }
    private static List<String> strings(BsonArray values) {
        if (values.size() > MAX_PATHS) throw new IllegalArgumentException("Delay path bounds");
        return values.stream().map(v -> v.asString().getValue()).toList();
    }
    private static boolean validPath(String path) { return path != null && path.length() <= 1024 && path.matches("(main|interaction|death|transition)(/[0-9a-f]+)*"); }
    private static void sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !source.getLocation().equals(ActionWithDelay.class.getProtectionDomain().getCodeSource().getLocation())) throw new IllegalArgumentException("Foreign delay implementation");
    }
    private static VarHandle field(Class<?> owner, String name, Class<?> type) {
        sameArtifact(owner);
        try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static final class Access {
        static final VarHandle RANGE = field(ActionWithDelay.class, "delayRange", double[].class), DELAY = field(ActionWithDelay.class, "delay", double.class),
                DELAYING = field(ActionWithDelay.class, "isDelaying", boolean.class), AFTER = field(ActionTimeout.class, "delayAfter", boolean.class),
                CHILD = field(ActionTimeout.class, "action", com.hypixel.hytale.server.npc.instructions.Action.class),
                REGISTERED = field(EntitySupport.class, "delayingComponents", List.class);
    }
}
