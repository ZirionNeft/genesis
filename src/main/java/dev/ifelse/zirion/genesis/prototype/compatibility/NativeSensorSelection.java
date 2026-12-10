package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityPrioritiser;
import org.bson.*;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/** Read-only configuration of audited sensor dependencies. Target memory, caches and subscriptions remain unqualified. */
final class NativeSensorSelection {
    static final String OWNER = "com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntityBase";
    static final String DEFAULT_PRIORITISER = "com.hypixel.hytale.server.npc.corecomponents.entity.prioritisers.SensorEntityPrioritiserDefault";
    static final String ATTITUDE_PRIORITISER = "com.hypixel.hytale.server.npc.corecomponents.entity.prioritisers.SensorEntityPrioritiserAttitude";
    static final String DEFAULT_COLLECTOR = "com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector$1";
    static final String COMBAT_COLLECTOR = "com.hypixel.hytale.builtin.npccombatactionevaluator.corecomponents.CombatTargetCollector";
    static final String ENCOUNTER_COLLECTOR = "com.hypixel.hytale.builtin.encountermanager.npc.EncounterMemberCollector";
    private NativeSensorSelection() { }

    record Pin(String owner, String name, String type, List<String> attitudes, List<Integer> priorities, String rememberFor) {
        Pin {
            attitudes = List.copyOf(attitudes); priorities = List.copyOf(priorities);
            if (!OWNER.equals(owner) || type == null) throw new IllegalArgumentException("Invalid sensor dependency owner/type");
            boolean attitude = ATTITUDE_PRIORITISER.equals(type);
            boolean prioritiser = attitude || DEFAULT_PRIORITISER.equals(type);
            boolean encounter = ENCOUNTER_COLLECTOR.equals(type);
            if ((!prioritiser && !encounter && !DEFAULT_COLLECTOR.equals(type) && !COMBAT_COLLECTOR.equals(type))
                    || !(prioritiser ? "prioritiser" : "collector").equals(name)) throw new IllegalArgumentException("Unsupported sensor dependency");
            if (attitude) {
                if (attitudes.size() > Attitude.values().length || new HashSet<>(attitudes).size() != attitudes.size()
                        || priorities.size() != Attitude.values().length) throw new IllegalArgumentException("Bounded sensor priorities");
                var expected = new ArrayList<>(Collections.nCopies(Attitude.values().length, -1));
                for (int i = 0; i < attitudes.size(); i++) expected.set(Attitude.valueOf(attitudes.get(i)).ordinal(), i);
                if (!expected.equals(priorities)) throw new IllegalArgumentException("Inconsistent native priority mapping");
            } else if (!attitudes.isEmpty() || !priorities.isEmpty()) {
                throw new IllegalArgumentException("Unexpected sensor priorities");
            }
            if (encounter) {
                new NativeParameterPins.Pin(type, "rememberFor", "float", rememberFor);
            } else if (rememberFor != null) {
                throw new IllegalArgumentException("Unexpected collector duration");
            }
        }
        String key() { return owner + "#" + name; }
        int elementCount() { return attitudes.size() + priorities.size() + (rememberFor == null ? 0 : 1); }
        BsonDocument bson() {
            return new BsonDocument("Owner", new BsonString(owner)).append("Name", new BsonString(name)).append("Type", new BsonString(type))
                    .append("Attitudes", new BsonArray(attitudes.stream().map(BsonString::new).toList()))
                    .append("Priorities", new BsonArray(priorities.stream().map(BsonInt32::new).toList()))
                    .append("RememberFor", rememberFor == null ? BsonNull.VALUE : new BsonString(rememberFor));
        }
        static Pin decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Owner", "Name", "Type", "Attitudes", "Priorities", "RememberFor");
            if (doc.getArray("Attitudes").size() > Attitude.values().length || doc.getArray("Priorities").size() > Attitude.values().length) throw new IllegalArgumentException("Bounded sensor priorities");
            return new Pin(doc.getString("Owner").getValue(), doc.getString("Name").getValue(), doc.getString("Type").getValue(),
                    doc.getArray("Attitudes").stream().map(v -> v.asString().getValue()).toList(),
                    doc.getArray("Priorities").stream().map(v -> v.asInt32().getValue()).toList(),
                    doc.isNull("RememberFor") ? null : doc.getString("RememberFor").getValue());
        }
    }
    static boolean parameter(Field field) {
        if (!OWNER.equals(field.getDeclaringClass().getName())) return false;
        Class<?> expected = switch (field.getName()) { case "prioritiser" -> ISensorEntityPrioritiser.class; case "collector" -> ISensorEntityCollector.class; default -> null; };
        if (expected == null) return false;
        if (field.getType() != expected || field.getModifiers() != (Modifier.PROTECTED | Modifier.FINAL)) throw new IllegalArgumentException("Sensor dependency declaration changed");
        NativeBindingContext.sameArtifact(field.getDeclaringClass());
        return true;
    }
    static Pin read(Field field, Object object) {
        if (!parameter(field) || object == null) throw new IllegalArgumentException("Missing/unaudited sensor dependency");
        var type = object.getClass(); var access = ACCESS.get(type);
        var attitudes = new ArrayList<String>(); var priorities = new ArrayList<Integer>(); String rememberFor = null;
        try {
            if (ATTITUDE_PRIORITISER.equals(type.getName())) {
                var order = (Attitude[])access.get("attitudeByPriority").get(object); var mapping = (int[])access.get("attitudeToPriority").get(object);
                if (order == null || mapping == null || order.length > Attitude.values().length || mapping.length != Attitude.values().length) throw new IllegalArgumentException("Unsupported native priority arrays");
                for (var attitude : order) {
                    if (attitude == null) throw new IllegalArgumentException("Null native attitude");
                    attitudes.add(attitude.name());
                }
                for (int priority : mapping) priorities.add(priority);
            } else if (ENCOUNTER_COLLECTOR.equals(type.getName())) {
                rememberFor = NativeParameterPins.encode(float.class, access.get("rememberFor").get(object));
            }
        } catch (IllegalAccessException failure) { throw new IllegalArgumentException("Cannot read sensor dependency", failure); }
        return new Pin(field.getDeclaringClass().getName(), field.getName(), type.getName(), attitudes, priorities, rememberFor);
    }
    private record Declaration(String type, boolean finalField) { }
    private static final Map<String, Map<String, Declaration>> DECLARATIONS = declarations();
    private static final ClassValue<Map<String, Field>> ACCESS = new ClassValue<>() {
        @Override protected Map<String, Field> computeValue(Class<?> type) {
            // Check the class before invoking any methods or inspecting arbitrary dependency fields.
            var expected = DECLARATIONS.get(type.getName());
            if (expected == null || type.getSuperclass() != Object.class) throw new IllegalArgumentException("Unsupported sensor dependency implementation");
            NativeBindingContext.sameArtifact(type);
            var actual = new TreeMap<String, Declaration>(); var fields = new TreeMap<String, Field>();
            for (var field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers(); if (Modifier.isStatic(modifiers)) continue;
                if (field.isSynthetic() || modifiers != (Modifier.PRIVATE | (Modifier.isFinal(modifiers) ? Modifier.FINAL : 0))) throw new IllegalArgumentException("Sensor dependency field modifiers changed");
                actual.put(field.getName(), new Declaration(field.getType().getTypeName(), Modifier.isFinal(modifiers)));
                if (!field.trySetAccessible()) throw new IllegalArgumentException("Inaccessible sensor dependency");
                fields.put(field.getName(), field);
            }
            if (!actual.equals(expected)) throw new IllegalArgumentException("Sensor dependency fields changed");
            return Map.copyOf(fields);
        }
    };
    private static Map<String, Map<String, Declaration>> declarations() {
        return Map.of(
                DEFAULT_PRIORITISER, Map.of("playerPrioritiser", new Declaration(DEFAULT_PRIORITISER + "$DefaultPrioritiser", true), "npcPrioritiser", new Declaration(DEFAULT_PRIORITISER + "$DefaultPrioritiser", true)),
                ATTITUDE_PRIORITISER, Map.of("attitudeByPriority", new Declaration(Attitude.class.getName() + "[]", true), "attitudeToPriority", new Declaration("int[]", true)),
                DEFAULT_COLLECTOR, Map.of(),
                COMBAT_COLLECTOR, Map.of("executionSupport", new Declaration("com.hypixel.hytale.server.npc.instructions.ExecutionSupport", false),
                        "targetMemory", new Declaration("com.hypixel.hytale.builtin.npccombatactionevaluator.memory.TargetMemory", false), "closestHostileDistanceSquared", new Declaration("double", false)),
                ENCOUNTER_COLLECTOR, Map.of("rememberFor", new Declaration("float", true), "members", new Declaration("com.hypixel.hytale.builtin.encountermanager.EncounterMembers", false)));
    }
}
