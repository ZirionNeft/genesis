package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.corecomponents.ActionBase;
import com.hypixel.hytale.server.npc.corecomponents.SensorBase;
import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;

import java.lang.reflect.Modifier;
import java.util.*;

/** Read-only schema inventory of the bounded annotated graph, not a heap walk or restoration certificate. */
final class NativeInstructionInventory {
    private NativeInstructionInventory() { }

    enum Storage { WRITABLE_SLOT, FINAL_VALUE, FINAL_REFERENCE }
    enum Coverage { SELECTED_BASE_FLAG, UNREVIEWED }
    record FieldInfo(String owner, String name, String type, Storage storage, Coverage coverage) {
        BsonDocument bson() {
            return new BsonDocument("Owner", new BsonString(owner)).append("Name", new BsonString(name))
                    .append("Type", new BsonString(type)).append("Storage", new BsonString(storage.name()))
                    .append("Coverage", new BsonString(coverage.name()));
        }
    }
    record TypeInfo(String type, int objects, List<String> paths, List<FieldInfo> fields) {
        TypeInfo { paths = List.copyOf(paths); fields = List.copyOf(fields); }
        BsonDocument bson() {
            return new BsonDocument("Type", new BsonString(type)).append("Objects", new BsonInt32(objects))
                    .append("Paths", new BsonArray(paths.stream().map(BsonString::new).toList()))
                    .append("Fields", new BsonArray(fields.stream().map(FieldInfo::bson).toList()));
        }
    }
    record Report(String graph, List<TypeInfo> types, List<FieldInfo> actionListFields) {
        Report { types = List.copyOf(types); actionListFields = List.copyOf(actionListFields); }
        int objects() { return types.stream().mapToInt(TypeInfo::objects).sum(); }
        int paths() { return types.stream().mapToInt(t -> t.paths.size()).sum(); }
        BsonDocument bson() {
            return new BsonDocument("Schema", new BsonInt32(1))
                    .append("ServerSha256", new BsonString(NativeTimerCheckpoint.SERVER_SHA256))
                    .append("Graph", new BsonString(graph)).append("CompleteRestoration", BsonBoolean.FALSE)
                    .append("Types", new BsonArray(types.stream().map(TypeInfo::bson).toList()))
                    .append("ActionListFieldSchema", new BsonArray(actionListFields.stream().map(FieldInfo::bson).toList()));
        }
    }

    static Report inspect(NativeTimerCheckpoint.VerifiedArtifact artifact, Map<String, IAnnotatedComponent> roots) {
        var classes = new TreeMap<String, Class<?>>();
        var objects = new TreeMap<String, Set<IAnnotatedComponent>>();
        var paths = new TreeMap<String, List<String>>();
        var fields = new TreeMap<String, List<FieldInfo>>();
        String graph = NativeTimerLayout.visitNodes(artifact, roots, (path, node) -> {
            // The transition adapter is our traversal wrapper, not native AI state.
            if (NativeTransitionGraph.isTraversalAdapter(node)) return;
            Class<?> type = node.getClass();
            if (!sameArtifact(type)) throw new IllegalArgumentException("Foreign inventory component");
            String name = type.getName();
            if (!classes.containsKey(name)) {
                if (classes.size() >= 256) throw new IllegalArgumentException("Instruction type limit exceeded");
                classes.put(name, type); fields.put(name, fields(type));
                objects.put(name, Collections.newSetFromMap(new IdentityHashMap<>())); paths.put(name, new ArrayList<>());
            }
            objects.get(name).add(node); paths.get(name).add(path);
        });
        var types = new ArrayList<TypeInfo>();
        classes.forEach((name, type) -> types.add(new TypeInfo(name, objects.get(name).size(), paths.get(name), fields.get(name))));
        return new Report(graph, types, fields(ActionList.class));
    }

    private static List<FieldInfo> fields(Class<?> concrete) {
        var result = new ArrayList<FieldInfo>();
        int depth = 0;
        for (Class<?> type = concrete; type != Object.class; type = type.getSuperclass()) {
            if (type == null || ++depth > 32 || !sameArtifact(type)) throw new IllegalArgumentException("Unsupported instruction hierarchy");
            var declared = type.getDeclaredFields();
            if (declared.length > 256) throw new IllegalArgumentException("Instruction field limit exceeded");
            for (var field : declared) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                // Include synthetic instance fields: an outer-instance reference is still an unresolved dependency.
                boolean fixed = Modifier.isFinal(field.getModifiers());
                Class<?> valueType = field.getType();
                Storage storage = !fixed ? Storage.WRITABLE_SLOT
                        : valueType.isPrimitive() || valueType.isEnum() || valueType == String.class ? Storage.FINAL_VALUE : Storage.FINAL_REFERENCE;
                boolean baseFlag = (type == ActionBase.class && Set.of("triggered", "active").contains(field.getName()))
                        || (type == SensorBase.class && field.getName().equals("triggered"));
                result.add(new FieldInfo(type.getName(), field.getName(), valueType.getTypeName(), storage,
                        baseFlag ? Coverage.SELECTED_BASE_FLAG : Coverage.UNREVIEWED));
                if (result.size() > 512) throw new IllegalArgumentException("Instruction inherited field limit exceeded");
            }
        }
        result.sort(Comparator.comparing(FieldInfo::owner).thenComparing(FieldInfo::name));
        return List.copyOf(result);
    }

    private static boolean sameArtifact(Class<?> type) {
        var source = type.getProtectionDomain().getCodeSource();
        return source != null && source.getLocation().equals(Timer.class.getProtectionDomain().getCodeSource().getLocation());
    }
}
