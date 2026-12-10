package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import com.hypixel.hytale.server.npc.util.*;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Exact-JAR laboratory reader. Never invokes canExecute/hasCompletedRun, which mutate native cursors. */
final class NativeTransitionGraph {
    private NativeTransitionGraph() { }
    record Branch(int priority, int list) { }
    record Edge(int key, boolean composite, List<Branch> branches) {
        Edge { branches = List.copyOf(branches); }
    }
    record Sequence(boolean blocking, boolean atomic, List<String> actionTypes) {
        Sequence { actionTypes = List.copyOf(actionTypes); }
    }
    record Shape(boolean present, List<Edge> edges, List<Sequence> sequences) {
        Shape {
            edges = List.copyOf(edges); sequences = List.copyOf(sequences);
            if (edges.size() > 128 || sequences.size() > 256 || (!present && (!edges.isEmpty() || !sequences.isEmpty()))) {
                throw new IllegalArgumentException("Unsupported transition graph size/presence");
            }
            var keys = new HashSet<Integer>(); var used = new HashSet<Integer>();
            for (var edge : edges) {
                if (!keys.add(edge.key) || edge.branches.isEmpty() || edge.branches.size() > 16
                        || (!edge.composite && edge.branches.size() != 1)) throw new IllegalArgumentException("Invalid transition edge");
                int previous = Integer.MAX_VALUE;
                for (var branch : edge.branches) {
                    if (branch.priority < 0 || branch.priority > previous || branch.list < 0 || branch.list >= sequences.size()) {
                        throw new IllegalArgumentException("Invalid transition branch");
                    }
                    previous = branch.priority; used.add(branch.list);
                }
            }
            if (used.size() != sequences.size()) throw new IllegalArgumentException("Unreferenced transition sequence");
            if (!edges.stream().map(Edge::key).toList().equals(edges.stream().map(Edge::key).sorted().toList())) {
                throw new IllegalArgumentException("Unsorted transition edges");
            }
            int actions = 0;
            for (var sequence : sequences) {
                actions += sequence.actionTypes.size();
                if (actions > 1024 || sequence.actionTypes.stream().anyMatch(s -> s == null || s.length() > 512 || !s.matches("[A-Za-z0-9_.$]+"))) {
                    throw new IllegalArgumentException("Unsupported transition actions");
                }
            }
        }
        BsonDocument bson() {
            return new BsonDocument("Present", BsonBoolean.valueOf(present)).append("Edges", new BsonArray(edges.stream().map(e ->
                    new BsonDocument("Key", new BsonInt32(e.key)).append("Composite", BsonBoolean.valueOf(e.composite))
                            .append("Branches", new BsonArray(e.branches.stream().map(b -> new BsonDocument("Priority", new BsonInt32(b.priority))
                                    .append("List", new BsonInt32(b.list))).toList()))).toList()))
                    .append("Sequences", new BsonArray(sequences.stream().map(s -> new BsonDocument("Blocking", BsonBoolean.valueOf(s.blocking))
                            .append("Atomic", BsonBoolean.valueOf(s.atomic)).append("Types", new BsonArray(s.actionTypes.stream().map(BsonString::new).toList()))).toList()));
        }
        static Shape decode(BsonDocument doc) {
            keys(doc, "Present", "Edges", "Sequences");
            return new Shape(doc.getBoolean("Present").getValue(), doc.getArray("Edges").stream().map(v -> {
                var e = v.asDocument(); keys(e, "Key", "Composite", "Branches");
                return new Edge(e.getInt32("Key").getValue(), e.getBoolean("Composite").getValue(), e.getArray("Branches").stream().map(w -> {
                    var b = w.asDocument(); keys(b, "Priority", "List"); return new Branch(b.getInt32("Priority").getValue(), b.getInt32("List").getValue());
                }).toList());
            }).toList(), doc.getArray("Sequences").stream().map(v -> {
                var s = v.asDocument(); keys(s, "Blocking", "Atomic", "Types");
                return new Sequence(s.getBoolean("Blocking").getValue(), s.getBoolean("Atomic").getValue(),
                        s.getArray("Types").stream().map(BsonValue::asString).map(BsonString::getValue).toList());
            }).toList());
        }
    }

    record Cursors(Optional<Integer> runningEdge, List<Integer> holderIndices, List<Integer> actionIndices) {
        Cursors { Objects.requireNonNull(runningEdge); holderIndices = List.copyOf(holderIndices); actionIndices = List.copyOf(actionIndices); }
        void validate(Shape shape) {
            if (holderIndices.size() != shape.edges.size() || actionIndices.size() != shape.sequences.size()
                    || runningEdge.filter(k -> shape.edges.stream().noneMatch(e -> e.key == k)).isPresent()) {
                throw new IllegalArgumentException("Transition cursor scope mismatch");
            }
            for (int i = 0; i < holderIndices.size(); i++) {
                var edge = shape.edges.get(i); int cursor = holderIndices.get(i);
                if (cursor < 0 || cursor > (edge.composite ? edge.branches.size() : 0)) throw new IllegalArgumentException("Invalid holder cursor");
            }
            for (int i = 0; i < actionIndices.size(); i++) {
                int cursor = actionIndices.get(i);
                if (cursor < 0 || cursor > shape.sequences.get(i).actionTypes.size()) throw new IllegalArgumentException("Invalid action cursor");
            }
        }
    }

    record View(StateTransitionController controller, Shape shape, List<Object> holders, List<ActionList> lists) {
        Cursors cursors() {
            var running = controller == null ? null : Access.RUNNING.get(controller);
            Optional<Integer> edge = Optional.empty();
            var holderCursors = new ArrayList<Integer>();
            for (int i = 0; i < holders.size(); i++) {
                var holder = holders.get(i);
                if (holder == running) edge = Optional.of(shape.edges.get(i).key);
                holderCursors.add(holder.getClass() == Access.COMPOSITE ? (int)Access.CURRENT.get(holder) : 0);
            }
            if (running != null && edge.isEmpty()) throw new IllegalArgumentException("Foreign running transition pointer");
            var cursor = new Cursors(edge, holderCursors, lists.stream().map(l -> (int)Access.ACTION_INDEX.get(l)).toList());
            cursor.validate(shape); return cursor;
        }
        void write(Cursors cursors) {
            cursors.validate(shape);
            for (int i = 0; i < lists.size(); i++) Access.ACTION_INDEX.set(lists.get(i), cursors.actionIndices.get(i));
            Object running = null;
            for (int i = 0; i < holders.size(); i++) {
                var holder = holders.get(i);
                if (holder.getClass() == Access.COMPOSITE) Access.CURRENT.set(holder, cursors.holderIndices.get(i));
                if (cursors.runningEdge.equals(Optional.of(shape.edges.get(i).key))) running = holder;
            }
            if (controller != null) Access.RUNNING.set(controller, running);
        }
        Map<String, IAnnotatedComponent> timerRoots() {
            var roots = new TreeMap<String, IAnnotatedComponent>();
            roots.put("transition", controller == null ? null : new SequenceRoot(new ActionList(com.hypixel.hytale.server.npc.instructions.Action.EMPTY_ARRAY)));
            for (var edge : shape.edges) {
                for (int i = 0; i < edge.branches.size(); i++) {
                    var b = edge.branches.get(i);
                    roots.put("transition/" + HexFormat.of().toHexDigits(edge.key) + "/" + i + "/" + b.priority + "/" + b.list,
                            new SequenceRoot(lists.get(b.list)));
                }
            }
            return roots;
        }
    }

    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, StateTransitionController controller) {
        Objects.requireNonNull(artifact);
        if (controller == null) return new View(null, new Shape(false, List.of(), List.of()), List.of(), List.of());
        if (controller.getClass() != StateTransitionController.class) throw new IllegalArgumentException("Unknown transition controller");
        var map = (Int2ObjectOpenHashMap<?>)Access.EDGES.get(controller);
        if (map.size() > 128) throw new IllegalArgumentException("Too many transition edges");
        var keys = map.keySet().toIntArray(); Arrays.sort(keys);
        var holders = new ArrayList<Object>(); var lists = new ArrayList<ActionList>();
        var seenHolders = Collections.newSetFromMap(new IdentityHashMap<>());
        var listIds = new IdentityHashMap<ActionList, Integer>(); var edges = new ArrayList<Edge>();
        int actionCount = 0;
        for (int key : keys) {
            var holder = map.get(key);
            if (holder == null || !seenHolders.add(holder)) throw new IllegalArgumentException("Null/aliased transition holder");
            holders.add(holder);
            boolean composite = holder.getClass() == Access.COMPOSITE;
            var branches = composite ? (List<?>)Access.BRANCHES.get(holder) : List.of(holder);
            if (branches.isEmpty() || branches.size() > 16) throw new IllegalArgumentException("Unsupported transition branches");
            var entries = new ArrayList<Branch>();
            for (var branch : branches) {
                if (branch == null || branch.getClass() != Access.PRIORITISED) throw new IllegalArgumentException("Unknown transition holder type");
                var list = (ActionList)Access.LIST.get(branch);
                if (list == null || list.getClass() != ActionList.class || list.actionCount() > 1024) throw new IllegalArgumentException("Unknown action list");
                Integer id = listIds.get(list);
                if (id == null) {
                    actionCount += list.actionCount();
                    if (lists.size() >= 256 || actionCount > 1024) throw new IllegalArgumentException("Transition sequence/action limit exceeded");
                    id = lists.size(); listIds.put(list, id); lists.add(list);
                }
                entries.add(new Branch((int)Access.PRIORITY.get(branch), id));
            }
            edges.add(new Edge(key, composite, entries));
        }
        var sequences = lists.stream().map(l -> {
            var types = new ArrayList<String>();
            for (int i = 0; i < l.actionCount(); i++) types.add(Objects.requireNonNull(l.getComponent(i)).getClass().getName());
            return new Sequence((boolean)Access.BLOCKING.get(l), (boolean)Access.ATOMIC.get(l), types);
        }).toList();
        var view = new View(controller, new Shape(true, edges, sequences), List.copyOf(holders), List.copyOf(lists));
        view.cursors(); return view;
    }

    /** Deliberately synthetic cursor positions on a newly spawned Frozen lab fixture; executes no action. */
    static void seedFixture(View view) {
        if (view.shape.edges.isEmpty()) throw new IllegalArgumentException("No transition fixture edges");
        var holders = view.shape.edges.stream().map(e -> e.composite ? Math.min(1, e.branches.size()) : 0).toList();
        var actions = view.shape.sequences.stream().map(s -> Math.min(1, s.actionTypes.size())).toList();
        view.write(new Cursors(Optional.of(view.shape.edges.getFirst().key), holders, actions));
    }

    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.EDGES); Objects.requireNonNull(Access.ACTION_INDEX); }
        catch (LinkageError | RuntimeException error) { throw new IOException("Native transition access unavailable", error); }
    }
    static void keys(BsonDocument doc, String... keys) {
        if (!doc.keySet().equals(Set.of(keys))) throw new IllegalArgumentException("Unknown/missing transition fields");
    }
    static boolean isTraversalAdapter(IAnnotatedComponent node) { return node instanceof SequenceRoot; }
    static ActionList traversalList(IAnnotatedComponent node) { return ((SequenceRoot)node).list; }

    private record SequenceRoot(ActionList list) implements IAnnotatedComponentCollection {
        @Override public int componentCount() { return list.actionCount(); }
        @Override public IAnnotatedComponent getComponent(int index) { return list.getComponent(index); }
        @Override public void getInfo(ExecutionSupport support, ComponentInfo info) { }
        @Override public void setContext(IAnnotatedComponent parent, int index) { throw new UnsupportedOperationException(); }
        @Override public IAnnotatedComponent getParent() { return null; }
        @Override public int getIndex() { return -1; }
    }
    private static final class Access {
        static final Class<?> PRIORITISED = nested("PrioritisedActionList"), COMPOSITE = nested("CompositeActionList");
        static final VarHandle EDGES = field(StateTransitionController.class, "stateTransitionActions", Int2ObjectOpenHashMap.class);
        static final VarHandle RUNNING = field(StateTransitionController.class, "runningActions", nested("IActionListHolder"));
        static final VarHandle BRANCHES = field(COMPOSITE, "actionLists", List.class), CURRENT = field(COMPOSITE, "currentIndex", int.class);
        static final VarHandle PRIORITY = field(PRIORITISED, "priority", int.class), LIST = field(PRIORITISED, "actionList", ActionList.class);
        static final VarHandle ACTION_INDEX = field(ActionList.class, "actionIndex", int.class), BLOCKING = field(ActionList.class, "blocking", boolean.class),
                ATOMIC = field(ActionList.class, "atomic", boolean.class);
        static Class<?> nested(String name) {
            try { return Class.forName(StateTransitionController.class.getName() + "$" + name, false, StateTransitionController.class.getClassLoader()); }
            catch (ClassNotFoundException error) { throw new ExceptionInInitializerError(error); }
        }
        static VarHandle field(Class<?> type, String name, Class<?> fieldType) {
            if (!type.getProtectionDomain().getCodeSource().getLocation().equals(com.hypixel.hytale.server.npc.util.Timer.class.getProtectionDomain().getCodeSource().getLocation())) {
                throw new IllegalStateException("Mixed native transition artifacts");
            }
            try { return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, name, fieldType); }
            catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
        }
    }
}
