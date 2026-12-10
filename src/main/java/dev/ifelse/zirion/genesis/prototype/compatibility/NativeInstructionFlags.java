package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.corecomponents.ActionBase;
import com.hypixel.hytale.server.npc.corecomponents.SensorBase;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Base flags only, never the complete runtime state of a concrete native action/sensor. */
final class NativeInstructionFlags {
    private NativeInstructionFlags() { }
    record Entry(String type, boolean action, boolean once, List<String> paths) {
        Entry {
            paths = List.copyOf(paths);
            if (type == null || type.length() > 512 || !type.matches("[A-Za-z0-9_.$]+") || paths.isEmpty() || paths.size() > 4096
                    || paths.stream().anyMatch(p -> p.length() > 1024 || !p.matches("(main|interaction|death|transition)(/[0-9a-f]+)*"))
                    || new HashSet<>(paths).size() != paths.size()) throw new IllegalArgumentException("Invalid instruction flag binding");
        }
    }
    record Flags(boolean triggered, boolean active) { }
    record Snapshot(String graph, List<Entry> entries, List<Flags> flags) {
        Snapshot {
            entries = List.copyOf(entries); flags = List.copyOf(flags);
            if (graph == null || !graph.matches("[0-9a-f]{64}") || entries.size() > 4096 || entries.size() != flags.size()) throw new IllegalArgumentException("Invalid instruction flags");
            var paths = new HashSet<String>();
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                if ((!entry.action && flags.get(i).active) || !entry.paths.stream().allMatch(paths::add) || paths.size() > 4096) {
                    throw new IllegalArgumentException("Aliased paths/invalid sensor flag");
                }
            }
        }
        BsonDocument bson() {
            var values = new ArrayList<BsonValue>();
            for (int i = 0; i < entries.size(); i++) {
                var e = entries.get(i); var f = flags.get(i);
                values.add(new BsonDocument("Type", new BsonString(e.type)).append("Action", BsonBoolean.valueOf(e.action)).append("Once", BsonBoolean.valueOf(e.once))
                        .append("Paths", new BsonArray(e.paths.stream().map(BsonString::new).toList()))
                        .append("Triggered", BsonBoolean.valueOf(f.triggered)).append("Active", BsonBoolean.valueOf(f.active)));
            }
            return new BsonDocument("Graph", new BsonString(graph)).append("Entries", new BsonArray(values));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Graph", "Entries");
            var entries = new ArrayList<Entry>(); var flags = new ArrayList<Flags>();
            for (var value : doc.getArray("Entries")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Type", "Action", "Once", "Paths", "Triggered", "Active");
                entries.add(new Entry(e.getString("Type").getValue(), e.getBoolean("Action").getValue(), e.getBoolean("Once").getValue(),
                        e.getArray("Paths").stream().map(BsonValue::asString).map(BsonString::getValue).toList()));
                flags.add(new Flags(e.getBoolean("Triggered").getValue(), e.getBoolean("Active").getValue()));
            }
            return new Snapshot(doc.getString("Graph").getValue(), entries, flags);
        }
        Runnable prepareRestore(View target) {
            if (!graph.equals(target.snapshot.graph) || !entries.equals(target.snapshot.entries)) throw new IllegalArgumentException("Instruction flag binding/once/aliases changed");
            return () -> {
                for (int i = 0; i < target.objects.size(); i++) {
                    var node = target.objects.get(i); var value = flags.get(i);
                    if (entries.get(i).action) { Access.ACTION_TRIGGERED.set(node, value.triggered); Access.ACTION_ACTIVE.set(node, value.active); }
                    else {
                        Access.SENSOR_TRIGGERED.set(node, value.triggered);
                    }
                }
            };
        }
    }
    record View(Snapshot snapshot, List<IAnnotatedComponent> objects) { }
    static View read(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots) {
        var objects = new ArrayList<IAnnotatedComponent>(); var ids = new IdentityHashMap<IAnnotatedComponent, Integer>();
        var paths = new ArrayList<List<String>>();
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            if (node instanceof ActionBase || node instanceof SensorBase) {
                if (!node.getClass().getProtectionDomain().getCodeSource().getLocation().equals(ActionBase.class.getProtectionDomain().getCodeSource().getLocation())) {
                    throw new IllegalArgumentException("Foreign instruction base implementation");
                }
                Integer id = ids.get(node);
                if (id == null) { id = objects.size(); ids.put(node, id); objects.add(node); paths.add(new ArrayList<>()); }
                paths.get(id).add(path);
            }
        });
        var entries = new ArrayList<Entry>(); var flags = new ArrayList<Flags>();
        for (int i = 0; i < objects.size(); i++) {
            var node = objects.get(i); boolean action = node instanceof ActionBase;
            entries.add(new Entry(node.getClass().getName(), action, action ? (boolean)Access.ACTION_ONCE.get(node) : (boolean)Access.SENSOR_ONCE.get(node), paths.get(i)));
            flags.add(new Flags(action ? (boolean)Access.ACTION_TRIGGERED.get(node) : (boolean)Access.SENSOR_TRIGGERED.get(node), action && (boolean)Access.ACTION_ACTIVE.get(node)));
        }
        return new View(new Snapshot(graph, entries, flags), List.copyOf(objects));
    }
    static void seedFixture(View view) {
        // Raw base fields on a new Frozen fixture only: never invoke potentially effectful activate/setOnce overrides.
        var flags = view.snapshot.flags.stream().map(f -> new Flags(true, f.active)).toList();
        new Snapshot(view.snapshot.graph, view.snapshot.entries, flags).prepareRestore(view).run();
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.ACTION_TRIGGERED); Objects.requireNonNull(Access.SENSOR_TRIGGERED); }
        catch (RuntimeException | LinkageError error) { throw new IOException("Native instruction flag access unavailable", error); }
    }
    private static final class Access {
        static final VarHandle ACTION_ONCE = field(ActionBase.class, "once"), ACTION_TRIGGERED = field(ActionBase.class, "triggered"), ACTION_ACTIVE = field(ActionBase.class, "active"),
                SENSOR_ONCE = field(SensorBase.class, "once"), SENSOR_TRIGGERED = field(SensorBase.class, "triggered");
        static VarHandle field(Class<?> type, String name) {
            if (!type.getProtectionDomain().getCodeSource().getLocation().equals(com.hypixel.hytale.server.npc.util.Timer.class.getProtectionDomain().getCodeSource().getLocation())) {
                throw new IllegalStateException("Mixed instruction artifacts");
            }
            try { return MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, name, boolean.class); }
            catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
        }
    }
}
