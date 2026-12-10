package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Context-only binding guard. It neither rewrites parent/index nor certifies definitions, parameters, ownership or restoration. */
final class NativeBindingContext {
    private static final int MAX_NODES = 4096, MAX_DEPTH = 128;
    private NativeBindingContext() { }
    record Node(String type, List<String> paths, int index, String parent) {
        Node {
            paths = List.copyOf(paths);
            if (!validType(type) || paths.size() > MAX_NODES || new HashSet<>(paths).size() != paths.size()
                    || paths.stream().anyMatch(p -> p == null || p.length() > 1024 || !p.matches("(main|interaction|death|transition)(/[0-9a-f]+)*"))
                    || parent == null || !(parent.equals("null") || parent.matches("node/(0|[1-9][0-9]{0,3})") || parent.matches("anchor/[a-z][a-z0-9_]{0,63}"))) {
                throw new IllegalArgumentException("Invalid native binding context node");
            }
        }
    }
    record Snapshot(String graph, Map<String, String> anchors, List<Node> nodes) {
        Snapshot {
            anchors = Collections.unmodifiableMap(new TreeMap<>(anchors)); nodes = List.copyOf(nodes);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || anchors.size() > 8 || nodes.size() > MAX_NODES
                    || anchors.entrySet().stream().anyMatch(e -> !e.getKey().matches("[a-z][a-z0-9_]{0,63}") || !validType(e.getValue()))) {
                throw new IllegalArgumentException("Invalid native binding context");
            }
            var paths = new HashSet<String>(); var reachable = new HashSet<Integer>();
            for (int i = 0; i < nodes.size(); i++) {
                var node = nodes.get(i);
                if (!node.paths.stream().allMatch(paths::add) || paths.size() > MAX_NODES) throw new IllegalArgumentException("Duplicate/bounded context path");
                if (node.parent.startsWith("anchor/") && !anchors.containsKey(node.parent.substring(7))) throw new IllegalArgumentException("Unknown context anchor");
                // Bound every chain, including parent-only nodes, before accepting the descriptor.
                var chain = new HashSet<Integer>(); int id = i;
                while (id >= 0) {
                    if (id >= nodes.size() || !chain.add(id) || chain.size() > MAX_DEPTH) throw new IllegalArgumentException("Cyclic/unbound/deep parent context");
                    String parent = nodes.get(id).parent;
                    id = parent.startsWith("node/") ? Integer.parseInt(parent.substring(5)) : -1;
                }
                if (!node.paths.isEmpty()) reachable.addAll(chain);
            }
            if (reachable.size() != nodes.size()) throw new IllegalArgumentException("Orphan parent-only context node");
        }
        void requireMatch(Snapshot target) {
            if (!equals(target)) throw new IllegalArgumentException("Native parent/index/context aliases changed");
        }
        BsonDocument bson() {
            return new BsonDocument("Schema", new BsonInt32(1)).append("Graph", new BsonString(graph))
                    .append("Anchors", new BsonArray(anchors.entrySet().stream().map(e -> new BsonDocument("Key", new BsonString(e.getKey())).append("Type", new BsonString(e.getValue()))).toList()))
                    .append("Nodes", new BsonArray(nodes.stream().map(n -> new BsonDocument("Type", new BsonString(n.type))
                            .append("Paths", new BsonArray(n.paths.stream().map(BsonString::new).toList())).append("Index", new BsonInt32(n.index)).append("Parent", new BsonString(n.parent))).toList()));
        }
        String sha256() {
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bson().toJson().getBytes(StandardCharsets.UTF_8))); }
            catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Schema", "Graph", "Anchors", "Nodes");
            if (doc.getInt32("Schema").getValue() != 1 || doc.getArray("Anchors").size() > 8 || doc.getArray("Nodes").size() > MAX_NODES) {
                throw new IllegalArgumentException("Unknown/bounded context schema");
            }
            var anchors = new TreeMap<String, String>();
            for (var value : doc.getArray("Anchors")) {
                var a = value.asDocument(); NativeTransitionGraph.keys(a, "Key", "Type");
                if (anchors.put(a.getString("Key").getValue(), a.getString("Type").getValue()) != null) throw new IllegalArgumentException("Duplicate context anchor");
            }
            var nodes = doc.getArray("Nodes").stream().map(v -> {
                var n = v.asDocument(); NativeTransitionGraph.keys(n, "Type", "Paths", "Index", "Parent");
                if (n.getArray("Paths").size() > MAX_NODES) throw new IllegalArgumentException("Context path bounds");
                return new Node(n.getString("Type").getValue(), n.getArray("Paths").stream().map(p -> p.asString().getValue()).toList(),
                        n.getInt32("Index").getValue(), n.getString("Parent").getValue());
            }).toList();
            return new Snapshot(doc.getString("Graph").getValue(), anchors, nodes);
        }
    }

    static Snapshot inspect(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots,
                            Map<String, ? extends IAnnotatedComponent> anchors) {
        return read(artifact, roots, anchors).snapshot();
    }
    /** Ephemeral native bindings, consumed in the same world callback; never serialized. */
    record View(Snapshot snapshot, List<IAnnotatedComponent> objects) {
        View { objects = List.copyOf(objects); }
    }
    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots,
                     Map<String, ? extends IAnnotatedComponent> anchors) {
        Objects.requireNonNull(artifact);
        var anchorNames = new IdentityHashMap<IAnnotatedComponent, String>(); var anchorTypes = new TreeMap<String, String>();
        new TreeMap<>(anchors).forEach((key, value) -> {
            Objects.requireNonNull(value); sameArtifact(value.getClass());
            if (anchorNames.put(value, key) != null) throw new IllegalArgumentException("Aliased context anchors");
            anchorTypes.put(key, value.getClass().getName());
        });
        var objects = new ArrayList<IAnnotatedComponent>(); var ids = new IdentityHashMap<IAnnotatedComponent, Integer>(); var paths = new ArrayList<List<String>>();
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            if (NativeTransitionGraph.isTraversalAdapter(node)) return;
            sameArtifact(node.getClass());
            if (anchorNames.containsKey(node)) throw new IllegalArgumentException("Context anchor appears inside graph");
            Integer id = ids.get(node);
            if (id == null) { id = append(node, objects, ids, paths); }
            paths.get(id).add(path);
        });
        var nodes = new ArrayList<Node>();
        for (int i = 0; i < objects.size(); i++) {
            var node = objects.get(i); var parent = node.getParent(); String parentId = "null";
            if (parent != null) {
                sameArtifact(parent.getClass());
                String anchor = anchorNames.get(parent);
                if (anchor != null) {
                    parentId = "anchor/" + anchor;
                } else {
                    if (parent instanceof Role) throw new IllegalArgumentException("Context escapes the current role");
                    Integer id = ids.get(parent);
                    if (id == null) id = append(parent, objects, ids, paths);
                    parentId = "node/" + id;
                }
            }
            nodes.add(new Node(node.getClass().getName(), paths.get(i), node.getIndex(), parentId));
        }
        return new View(new Snapshot(graph, anchorTypes, nodes), objects);
    }
    private static int append(IAnnotatedComponent node, List<IAnnotatedComponent> objects, IdentityHashMap<IAnnotatedComponent, Integer> ids, List<List<String>> paths) {
        if (objects.size() >= MAX_NODES) throw new IllegalArgumentException("Native context node bounds");
        int id = objects.size(); objects.add(node); ids.put(node, id); paths.add(new ArrayList<>()); return id;
    }
    private static boolean validType(String value) { return value != null && value.length() <= 512 && value.matches("[A-Za-z0-9_.$]+"); }
    static void sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || !source.getLocation().equals(Timer.class.getProtectionDomain().getCodeSource().getLocation())) throw new IllegalArgumentException("Foreign annotated context");
    }
}
