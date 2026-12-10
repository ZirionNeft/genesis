package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.corecomponents.utility.ActionSequence;
import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Positions of known ActionList owners, including hidden lists and cross-owner aliases. No action execution. */
final class NativeActionQueues {
    private NativeActionQueues() { }
    record Owner(String path, String type) {
        Owner {
            if (path == null || path.length() > 1024 || !path.matches("(main|interaction|death|transition)(/[0-9a-f]+)*")
                    || type == null || type.length() > 512 || !type.matches("[A-Za-z0-9_.$]+")) throw new IllegalArgumentException("Invalid queue owner");
        }
    }
    record Queue(List<Owner> owners, boolean blocking, boolean atomic, List<String> actions, int cursor) {
        Queue {
            owners = List.copyOf(owners); actions = List.copyOf(actions);
            if (owners.isEmpty() || owners.size() > 4096 || actions.size() > 4096 || cursor < 0 || cursor > actions.size()
                    || actions.stream().anyMatch(s -> s == null || s.length() > 512 || !s.matches("[A-Za-z0-9_.$]+"))) {
                throw new IllegalArgumentException("Invalid queue shape/cursor");
            }
        }
        boolean sameBinding(Queue other) { return owners.equals(other.owners) && blocking == other.blocking && atomic == other.atomic && actions.equals(other.actions); }
    }
    record Snapshot(String graph, List<Queue> queues) {
        Snapshot {
            queues = List.copyOf(queues);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || queues.size() > 1024) throw new IllegalArgumentException("Invalid queue snapshot");
            var paths = new HashSet<String>(); int actions = 0;
            for (var queue : queues) {
                actions += queue.actions.size();
                if (actions > 4096 || !queue.owners.stream().allMatch(o -> paths.add(o.path)) || paths.size() > 4096) {
                    throw new IllegalArgumentException("Duplicate queue owner/queue bounds");
                }
            }
        }
        Runnable prepareRestore(View target) {
            if (!graph.equals(target.snapshot.graph) || queues.size() != target.snapshot.queues.size()) throw new IllegalArgumentException("Queue graph mismatch");
            for (int i = 0; i < queues.size(); i++) {
                if (!queues.get(i).sameBinding(target.snapshot.queues.get(i))) {
                    throw new IllegalArgumentException("Queue owner/shape/alias mismatch");
                }
            }
            return () -> {
                for (int i = 0; i < queues.size(); i++) {
                    // Native empty singleton is shared beyond this NPC. Its only valid cursor is already zero.
                    if (!queues.get(i).actions.isEmpty()) Access.INDEX.set(target.lists.get(i), queues.get(i).cursor);
                }
            };
        }
        void validateTransitions(NativeTransitionCheckpoint transition) {
            var ownerQueues = new HashMap<String, Integer>();
            for (int i = 0; i < queues.size(); i++) {
                for (var owner : queues.get(i).owners) {
                    if (owner.type.equals(ActionList.class.getName())) ownerQueues.put(owner.path, i);
                }
            }
            var listToQueue = new HashMap<Integer, Integer>(); var queueToList = new HashMap<Integer, Integer>();
            for (var edge : transition.shape().edges()) {
                for (int i = 0; i < edge.branches().size(); i++) {
                    var branch = edge.branches().get(i);
                    String path = "transition/" + HexFormat.of().toHexDigits(edge.key()) + "/" + i + "/" + branch.priority() + "/" + branch.list();
                    Integer id = ownerQueues.remove(path);
                    if (id == null) throw new IllegalArgumentException("Missing transition queue owner");
                    var queue = queues.get(id); var sequence = transition.shape().sequences().get(branch.list());
                    Integer oldQueue = listToQueue.putIfAbsent(branch.list(), id), oldList = queueToList.putIfAbsent(id, branch.list());
                    if ((oldQueue != null && !oldQueue.equals(id)) || (oldList != null && oldList != branch.list())
                            || queue.blocking != sequence.blocking() || queue.atomic != sequence.atomic() || !queue.actions.equals(sequence.actionTypes())
                            || queue.cursor != transition.cursors().actionIndices().get(branch.list())) {
                        throw new IllegalArgumentException("Conflicting transition queue alias/shape/cursor");
                    }
                }
            }
            if (!ownerQueues.isEmpty()) throw new IllegalArgumentException("Unknown transition queue owner");
        }
        BsonDocument bson() {
            return new BsonDocument("Graph", new BsonString(graph)).append("Queues", new BsonArray(queues.stream().map(q ->
                    new BsonDocument("Owners", new BsonArray(q.owners.stream().map(o -> new BsonDocument("Path", new BsonString(o.path)).append("Type", new BsonString(o.type))).toList()))
                            .append("Blocking", BsonBoolean.valueOf(q.blocking)).append("Atomic", BsonBoolean.valueOf(q.atomic))
                            .append("Actions", new BsonArray(q.actions.stream().map(BsonString::new).toList())).append("Cursor", new BsonInt32(q.cursor))).toList()));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Graph", "Queues");
            return new Snapshot(doc.getString("Graph").getValue(), doc.getArray("Queues").stream().map(v -> {
                var q = v.asDocument(); NativeTransitionGraph.keys(q, "Owners", "Blocking", "Atomic", "Actions", "Cursor");
                return new Queue(q.getArray("Owners").stream().map(w -> {
                    var o = w.asDocument(); NativeTransitionGraph.keys(o, "Path", "Type"); return new Owner(o.getString("Path").getValue(), o.getString("Type").getValue());
                }).toList(), q.getBoolean("Blocking").getValue(), q.getBoolean("Atomic").getValue(),
                        q.getArray("Actions").stream().map(BsonValue::asString).map(BsonString::getValue).toList(), q.getInt32("Cursor").getValue());
            }).toList());
        }
    }
    record View(Snapshot snapshot, List<ActionList> lists) { }

    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots) {
        var lists = new ArrayList<ActionList>(); var ids = new IdentityHashMap<ActionList, Integer>();
        var owners = new ArrayList<List<Owner>>();
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            ActionList list;
            if (node instanceof Instruction) { sameArtifact(node.getClass()); list = (ActionList)InstructionAccess.LIST.get(node); }
            else if (node instanceof ActionSequence) { sameArtifact(node.getClass()); list = (ActionList)Access.SEQUENCE_LIST.get(node); }
            else if (NativeTransitionGraph.isTraversalAdapter(node) && !path.equals("transition")) {
                list = NativeTransitionGraph.traversalList(node);
            } else {
                return;
            }
            if (list == null || list.getClass() != ActionList.class) throw new IllegalArgumentException("Unknown owned ActionList");
            Integer id = ids.get(list);
            if (id == null) {
                if (lists.size() >= 1024 || list.actionCount() > 4096) throw new IllegalArgumentException("Owned queue bounds");
                id = lists.size(); ids.put(list, id); lists.add(list); owners.add(new ArrayList<>());
            }
            owners.get(id).add(new Owner(path, NativeTransitionGraph.isTraversalAdapter(node) ? ActionList.class.getName() : node.getClass().getName()));
        });
        var queues = new ArrayList<Queue>(); int actionCount = 0;
        for (int i = 0; i < lists.size(); i++) {
            var list = lists.get(i); actionCount += list.actionCount();
            if (actionCount > 4096) throw new IllegalArgumentException("Owned action limit exceeded");
            var types = new ArrayList<String>();
            for (int j = 0; j < list.actionCount(); j++) {
                var action = Objects.requireNonNull(list.getComponent(j)); sameArtifact(action.getClass()); types.add(action.getClass().getName());
            }
            queues.add(new Queue(owners.get(i), (boolean)Access.BLOCKING.get(list), (boolean)Access.ATOMIC.get(list), types, (int)Access.INDEX.get(list)));
        }
        return new View(new Snapshot(graph, queues), List.copyOf(lists));
    }

    static void seedFixture(View view) {
        var seeded = view.snapshot.queues.stream().map(q -> new Queue(q.owners, q.blocking, q.atomic, q.actions, Math.min(1, q.actions.size()))).toList();
        new Snapshot(view.snapshot.graph, seeded).prepareRestore(view).run();
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.INDEX); Objects.requireNonNull(InstructionAccess.LIST); }
        catch (RuntimeException | LinkageError error) { throw new IOException("Native owned queue access unavailable", error); }
    }
    private static void sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !source.getLocation().equals(Timer.class.getProtectionDomain().getCodeSource().getLocation())) throw new IllegalArgumentException("Foreign queue implementation");
    }
    private static VarHandle field(Class<?> owner, String name, Class<?> type) {
        sameArtifact(owner);
        try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
        catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
    }
    private static final class Access {
        static final VarHandle SEQUENCE_LIST = field(ActionSequence.class, "actions", ActionList.class), INDEX = field(ActionList.class, "actionIndex", int.class),
                BLOCKING = field(ActionList.class, "blocking", boolean.class), ATOMIC = field(ActionList.class, "atomic", boolean.class);
    }
    // Looking up this native class initializes NPCPlugin-dependent statics. Live setup verifies it; pure JUnit uses ActionSequence.
    private static final class InstructionAccess {
        static final VarHandle LIST = field(Instruction.class, "actions", ActionList.class);
    }
}
