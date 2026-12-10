package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import org.bson.*;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.util.*;

/** Read-only scalar pins and audited configuration containers. Never a general reflective state copier. */
final class NativeParameterPins {
    private static final int MAX_OBJECTS = 4104, MAX_FIELDS = 128, MAX_PINS = 32768, MAX_ARRAY = 1024, MAX_ELEMENTS = 65536;
    private NativeParameterPins() { }

    record Pin(String owner, String name, String type, String value) {
        Pin {
            if (!className(owner) || name == null || !name.matches("[A-Za-z_$][A-Za-z0-9_$]{0,255}") || !scalarType(type)
                    || (value != null && value.length() > 4096)) throw new IllegalArgumentException("Invalid scalar pin");
            if (value == null) {
                if (!type.equals("java.lang.String") && !type.startsWith("enum/")) throw new IllegalArgumentException("Null primitive pin");
            } else {
                switch (type) {
                    case "boolean" -> { if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("Boolean pin"); }
                    case "byte" -> canonicalInteger(value, Byte.parseByte(value));
                    case "short" -> canonicalInteger(value, Short.parseShort(value));
                    case "int" -> canonicalInteger(value, Integer.parseInt(value));
                    case "long" -> canonicalInteger(value, Long.parseLong(value));
                    case "char" -> { int n = Integer.parseInt(value); canonicalInteger(value, n); if (n < 0 || n > 65535) throw new IllegalArgumentException("Character pin"); }
                    case "float" -> { if (!value.matches("[0-9a-f]{8}")) throw new IllegalArgumentException("Float bits pin"); }
                    case "double" -> { if (!value.matches("[0-9a-f]{16}")) throw new IllegalArgumentException("Double bits pin"); }
                    default -> { if (type.startsWith("enum/") && !value.matches("[A-Za-z_$][A-Za-z0-9_$]{0,255}")) throw new IllegalArgumentException("Enum pin"); }
                }
            }
        }
        String key() { return owner + "#" + name; }
    }
    record ArrayPin(String owner, String name, String type, List<String> elements) {
        ArrayPin {
            if (type == null || !type.endsWith("[]")) throw new IllegalArgumentException("Invalid parameter array type");
            String elementType = type.substring(0, type.length() - 2);
            // Validate metadata even for a null or empty array.
            new Pin(owner, name, elementType, elementType.equals("java.lang.String") || elementType.startsWith("enum/") ? null : primitiveZero(elementType));
            if (elements != null) {
                if (elements.size() > MAX_ARRAY) throw new IllegalArgumentException("Parameter array bounds");
                elements = Collections.unmodifiableList(new ArrayList<>(elements));
                for (var element : elements) new Pin(owner, name, elementType, element);
            }
        }
        String key() { return owner + "#" + name; }
    }
    record MapPin(String owner, String name, Map<String, String> entries) {
        MapPin {
            new Pin(owner, name, "java.lang.String", null);
            if (entries != null) {
                if (entries.size() > MAX_ARRAY) throw new IllegalArgumentException("Parameter map bounds");
                var copy = new TreeMap<String, String>();
                entries.forEach((key, value) -> {
                    if (key == null) throw new IllegalArgumentException("Null parameter map key");
                    new Pin(owner, name, "java.lang.String", key); new Pin(owner, name, "java.lang.String", value);
                    copy.put(key, value);
                });
                entries = Collections.unmodifiableMap(copy);
            }
        }
        String key() { return owner + "#" + name; }
    }
    record EnumSetPin(String owner, String name, String enumType, List<String> elements) {
        EnumSetPin {
            if (!className(enumType)) throw new IllegalArgumentException("Invalid parameter enum type");
            new Pin(owner, name, "enum/" + enumType, null);
            if (elements != null) {
                if (elements.size() > MAX_ARRAY) throw new IllegalArgumentException("Parameter set bounds");
                elements = List.copyOf(elements);
                String previous = "";
                for (var element : elements) {
                    new Pin(owner, name, "enum/" + enumType, element);
                    if (element.compareTo(previous) <= 0) throw new IllegalArgumentException("Unsorted/duplicate parameter set element");
                    previous = element;
                }
            }
        }
        String key() { return owner + "#" + name; }
    }
    record Values(String type, List<Pin> fields, List<ArrayPin> arrays, List<MapPin> maps, List<EnumSetPin> sets, List<NativeParameterObjects.Pin> structures, List<NativeSensorSelection.Pin> selections) {
        Values(String type, List<Pin> fields) { this(type, fields, List.of()); }
        Values(String type, List<Pin> fields, List<ArrayPin> arrays) { this(type, fields, arrays, List.of(), List.of()); }
        Values(String type, List<Pin> fields, List<ArrayPin> arrays, List<MapPin> maps, List<EnumSetPin> sets) { this(type, fields, arrays, maps, sets, List.of()); }
        Values(String type, List<Pin> fields, List<ArrayPin> arrays, List<MapPin> maps, List<EnumSetPin> sets, List<NativeParameterObjects.Pin> structures) { this(type, fields, arrays, maps, sets, structures, List.of()); }
        Values {
            fields = List.copyOf(fields); arrays = List.copyOf(arrays); maps = List.copyOf(maps); sets = List.copyOf(sets); structures = List.copyOf(structures); selections = List.copyOf(selections);
            if (!className(type) || fields.size() + arrays.size() + maps.size() + sets.size() + structures.size() + selections.size() > MAX_FIELDS) throw new IllegalArgumentException("Bounded parameter fields");
            var keys = new HashSet<String>();
            for (var group : List.of(fields.stream().map(Pin::key).toList(), arrays.stream().map(ArrayPin::key).toList(),
                    maps.stream().map(MapPin::key).toList(), sets.stream().map(EnumSetPin::key).toList(), structures.stream().map(NativeParameterObjects.Pin::key).toList(), selections.stream().map(NativeSensorSelection.Pin::key).toList())) {
                String last = "";
                for (var key : group) {
                    if (key.compareTo(last) <= 0 || !keys.add(key)) throw new IllegalArgumentException("Unsorted/duplicate parameter slot");
                    last = key;
                }
            }
        }
        int pinCount() { return fields.size() + arrays.size() + maps.size() + sets.size() + structures.size() + selections.size(); }
        int elementCount() {
            return arrays.stream().mapToInt(a -> a.elements == null ? 0 : a.elements.size()).sum()
                    + maps.stream().mapToInt(m -> m.entries == null ? 0 : 2 * m.entries.size()).sum()
                    + sets.stream().mapToInt(s -> s.elements == null ? 0 : s.elements.size()).sum()
                    + structures.stream().mapToInt(NativeParameterObjects.Pin::elementCount).sum()
                    + selections.stream().mapToInt(NativeSensorSelection.Pin::elementCount).sum();
        }
    }
    record Snapshot(String contextSha256, Map<String, Values> objects, Map<Integer, NativeNpcGroups.Group> npcGroups) {
        Snapshot(String contextSha256, Map<String, Values> objects) { this(contextSha256, objects, Map.of()); }
        Snapshot {
            objects = Collections.unmodifiableMap(new TreeMap<>(objects));
            npcGroups = Collections.unmodifiableMap(new TreeMap<>(npcGroups));
            if (contextSha256 == null || !contextSha256.matches("[0-9a-f]{64}") || objects.size() > MAX_OBJECTS
                    || objects.keySet().stream().anyMatch(k -> !k.matches("node/(0|[1-9][0-9]{0,3})|anchor/[a-z][a-z0-9_]{0,63}"))
                    || objects.values().stream().mapToInt(Values::pinCount).sum() > MAX_PINS
                    || objects.values().stream().mapToInt(Values::elementCount).sum() > MAX_ELEMENTS) throw new IllegalArgumentException("Bounded parameter pins");
            NativeNpcGroups.validate(objects, npcGroups);
        }
        void validateContext(NativeBindingContext.Snapshot context) {
            if (!contextSha256.equals(context.sha256()) || objects.size() != context.nodes().size() + context.anchors().size()) throw new IllegalArgumentException("Parameter/context mismatch");
            for (int i = 0; i < context.nodes().size(); i++) requireType("node/" + i, context.nodes().get(i).type());
            context.anchors().forEach((name, type) -> requireType("anchor/" + name, type));
        }
        private void requireType(String key, String type) {
            if (!objects.containsKey(key) || !objects.get(key).type.equals(type)) throw new IllegalArgumentException("Parameter object/class mismatch");
        }
        void requireMatch(Snapshot target) {
            if (!equals(target)) throw new IllegalArgumentException("Native configuration parameters changed");
        }
        BsonDocument bson() {
            return new BsonDocument("Schema", new BsonInt32(6)).append("Context", new BsonString(contextSha256))
                    .append("Objects", new BsonArray(objects.entrySet().stream().map(e -> new BsonDocument("Key", new BsonString(e.getKey()))
                            .append("Type", new BsonString(e.getValue().type)).append("Fields", new BsonArray(e.getValue().fields.stream().map(p ->
                                    new BsonDocument("Owner", new BsonString(p.owner)).append("Name", new BsonString(p.name)).append("Type", new BsonString(p.type))
                                            .append("Value", p.value == null ? BsonNull.VALUE : new BsonString(p.value))).toList()))
                            .append("Arrays", new BsonArray(e.getValue().arrays.stream().map(a -> new BsonDocument("Owner", new BsonString(a.owner))
                                    .append("Name", new BsonString(a.name)).append("Type", new BsonString(a.type)).append("Elements", a.elements == null ? BsonNull.VALUE
                                            : new BsonArray(a.elements.stream().map(v -> v == null ? BsonNull.VALUE : (BsonValue)new BsonString(v)).toList()))).toList()))
                            .append("Maps", new BsonArray(e.getValue().maps.stream().map(m -> new BsonDocument("Owner", new BsonString(m.owner))
                                    .append("Name", new BsonString(m.name)).append("Entries", m.entries == null ? BsonNull.VALUE : new BsonArray(m.entries.entrySet().stream().map(entry ->
                                            new BsonDocument("Key", new BsonString(entry.getKey())).append("Value", entry.getValue() == null ? BsonNull.VALUE : new BsonString(entry.getValue()))).toList()))).toList()))
                            .append("Sets", new BsonArray(e.getValue().sets.stream().map(s -> new BsonDocument("Owner", new BsonString(s.owner))
                                    .append("Name", new BsonString(s.name)).append("EnumType", new BsonString(s.enumType))
                                    .append("Elements", s.elements == null ? BsonNull.VALUE : new BsonArray(s.elements.stream().map(BsonString::new).toList()))).toList()))
                            .append("Structures", new BsonArray(e.getValue().structures.stream().map(NativeParameterObjects.Pin::bson).toList()))
                            .append("Selections", new BsonArray(e.getValue().selections.stream().map(NativeSensorSelection.Pin::bson).toList()))).toList()))
                    .append("NpcGroups", new BsonArray(npcGroups.values().stream().map(NativeNpcGroups.Group::bson).toList()));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Schema", "Context", "Objects", "NpcGroups");
            if (doc.getInt32("Schema").getValue() != 6 || doc.getArray("Objects").size() > MAX_OBJECTS
                    || doc.getArray("NpcGroups").size() > NativeNpcGroups.MAX_GROUPS) throw new IllegalArgumentException("Unknown/bounded parameter schema");
            var objects = new TreeMap<String, Values>(); int total = 0, elements = 0;
            for (var value : doc.getArray("Objects")) {
                var obj = value.asDocument(); NativeTransitionGraph.keys(obj, "Key", "Type", "Fields", "Arrays", "Maps", "Sets", "Structures", "Selections");
                var fields = obj.getArray("Fields"); var arrays = obj.getArray("Arrays"); var maps = obj.getArray("Maps"); var sets = obj.getArray("Sets");
                var structures = obj.getArray("Structures");
                var selections = obj.getArray("Selections");
                int count = fields.size() + arrays.size() + maps.size() + sets.size() + structures.size() + selections.size(); total += count;
                if (count > MAX_FIELDS || total > MAX_PINS) throw new IllegalArgumentException("Bounded parameter fields");
                var pins = fields.stream().map(f -> {
                    var p = f.asDocument(); NativeTransitionGraph.keys(p, "Owner", "Name", "Type", "Value");
                    return new Pin(p.getString("Owner").getValue(), p.getString("Name").getValue(), p.getString("Type").getValue(),
                            p.get("Value").isNull() ? null : p.getString("Value").getValue());
                }).toList();
                var arrayPins = new ArrayList<ArrayPin>();
                for (var array : arrays) {
                    var a = array.asDocument(); NativeTransitionGraph.keys(a, "Owner", "Name", "Type", "Elements");
                    List<String> values = null;
                    if (!a.get("Elements").isNull()) {
                        var entries = a.getArray("Elements"); elements += entries.size();
                        if (entries.size() > MAX_ARRAY || elements > MAX_ELEMENTS) throw new IllegalArgumentException("Parameter element bounds");
                        values = entries.stream().map(v -> v.isNull() ? null : v.asString().getValue()).toList();
                    }
                    arrayPins.add(new ArrayPin(a.getString("Owner").getValue(), a.getString("Name").getValue(), a.getString("Type").getValue(), values));
                }
                var mapPins = new ArrayList<MapPin>();
                for (var map : maps) {
                    var m = map.asDocument(); NativeTransitionGraph.keys(m, "Owner", "Name", "Entries");
                    Map<String, String> entries = null;
                    if (!m.get("Entries").isNull()) {
                        var list = m.getArray("Entries"); elements += 2 * list.size();
                        if (list.size() > MAX_ARRAY || elements > MAX_ELEMENTS) throw new IllegalArgumentException("Parameter map bounds");
                        entries = new TreeMap<>();
                        for (var entry : list) {
                            var pair = entry.asDocument(); NativeTransitionGraph.keys(pair, "Key", "Value");
                            var key = pair.getString("Key").getValue();
                            if (entries.containsKey(key)) throw new IllegalArgumentException("Duplicate parameter map key");
                            entries.put(key, pair.get("Value").isNull() ? null : pair.getString("Value").getValue());
                        }
                    }
                    mapPins.add(new MapPin(m.getString("Owner").getValue(), m.getString("Name").getValue(), entries));
                }
                var setPins = new ArrayList<EnumSetPin>();
                for (var set : sets) {
                    var s = set.asDocument(); NativeTransitionGraph.keys(s, "Owner", "Name", "EnumType", "Elements");
                    List<String> members = null;
                    if (!s.get("Elements").isNull()) {
                        var list = s.getArray("Elements"); elements += list.size();
                        if (list.size() > MAX_ARRAY || elements > MAX_ELEMENTS) throw new IllegalArgumentException("Parameter set bounds");
                        members = list.stream().map(v -> v.asString().getValue()).toList();
                    }
                    setPins.add(new EnumSetPin(s.getString("Owner").getValue(), s.getString("Name").getValue(), s.getString("EnumType").getValue(), members));
                }
                var objectPins = new ArrayList<NativeParameterObjects.Pin>();
                for (var structure : structures) {
                    var pin = NativeParameterObjects.Pin.decode(structure.asDocument()); elements += pin.elementCount();
                    if (elements > MAX_ELEMENTS) throw new IllegalArgumentException("Object parameter element bounds");
                    objectPins.add(pin);
                }
                var selectionPins = new ArrayList<NativeSensorSelection.Pin>();
                for (var selection : selections) {
                    var pin = NativeSensorSelection.Pin.decode(selection.asDocument()); elements += pin.elementCount();
                    if (elements > MAX_ELEMENTS) throw new IllegalArgumentException("Sensor parameter element bounds");
                    selectionPins.add(pin);
                }
                if (objects.put(obj.getString("Key").getValue(), new Values(obj.getString("Type").getValue(), pins, arrayPins, mapPins, setPins, objectPins, selectionPins)) != null) throw new IllegalArgumentException("Duplicate parameter object");
            }
            var groups = new TreeMap<Integer, NativeNpcGroups.Group>(); int members = 0;
            for (var value : doc.getArray("NpcGroups")) {
                var group = NativeNpcGroups.Group.decode(value.asDocument()); members += group.members().size();
                if (members > NativeNpcGroups.MAX_TOTAL_MEMBERS || groups.put(group.index(), group) != null) throw new IllegalArgumentException("Duplicate/bounded NPC group definitions");
            }
            return new Snapshot(doc.getString("Context").getValue(), objects, groups);
        }
    }
    static Snapshot read(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeBindingContext.View context,
                         Map<String, ? extends IAnnotatedComponent> anchors) {
        var objects = readObjects(artifact, context, anchors);
        var groups = NativeNpcGroups.read(artifact, NativeNpcGroups.references(objects));
        var snapshot = new Snapshot(context.snapshot().sha256(), objects, groups); snapshot.validateContext(context.snapshot()); return snapshot;
    }
    /** Node values only. The complete snapshot additionally requires every referenced live NPC group definition. */
    static Map<String, Values> readObjects(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeBindingContext.View context,
                                         Map<String, ? extends IAnnotatedComponent> anchors) {
        Objects.requireNonNull(artifact);
        var objects = new TreeMap<String, Values>();
        for (int i = 0; i < context.objects().size(); i++) objects.put("node/" + i, values(context.objects().get(i)));
        anchors.forEach((name, object) -> objects.put("anchor/" + name, values(object)));
        return Collections.unmodifiableMap(objects);
    }
    private static Values values(IAnnotatedComponent object) {
        NativeBindingContext.sameArtifact(object.getClass());
        var pins = new ArrayList<Pin>(); var arrays = new ArrayList<ArrayPin>();
        var maps = new ArrayList<MapPin>(); var sets = new ArrayList<EnumSetPin>();
        var structures = new ArrayList<NativeParameterObjects.Pin>();
        var selections = new ArrayList<NativeSensorSelection.Pin>();
        for (var field : FIELDS.get(object.getClass())) {
            try {
                Object value = field.get(object);
                if (NativeSensorSelection.parameter(field)) {
                    selections.add(NativeSensorSelection.read(field, value));
                } else if (NativeParameterObjects.parameter(field)) {
                    structures.add(NativeParameterObjects.read(field, value));
                } else if (mapParameter(field)) {
                    maps.add(new MapPin(field.getDeclaringClass().getName(), field.getName(), readMap(value)));
                } else if (setParameter(field)) {
                    String enumType = CONFIG_SETS.get(field.getDeclaringClass().getName() + "#" + field.getName());
                    List<String> members = null;
                    if (value != null) {
                        if (!(value instanceof EnumSet<?> set) || value.getClass().getModule() != Object.class.getModule() || set.size() > MAX_ARRAY) {
                            throw new IllegalArgumentException("Unsupported configuration enum set");
                        }
                        members = set.stream().map(element -> {
                            if (!element.getDeclaringClass().getName().equals(enumType)) throw new IllegalArgumentException("Configuration enum type changed");
                            NativeBindingContext.sameArtifact(element.getDeclaringClass());
                            return element.name();
                        }).sorted().toList();
                    }
                    sets.add(new EnumSetPin(field.getDeclaringClass().getName(), field.getName(), enumType, members));
                } else if (field.getType().isArray()) {
                    List<String> elements = null;
                    if (value != null) {
                        int length = Array.getLength(value);
                        if (length > MAX_ARRAY) throw new IllegalArgumentException("Native parameter array bounds");
                        elements = new ArrayList<>(length);
                        for (int i = 0; i < length; i++) elements.add(encode(field.getType().getComponentType(), Array.get(value, i)));
                    }
                    arrays.add(new ArrayPin(field.getDeclaringClass().getName(), field.getName(), field.getType().getTypeName(), elements));
                } else {
                    pins.add(new Pin(field.getDeclaringClass().getName(), field.getName(), typeName(field.getType()), encode(field.getType(), value)));
                }
            } catch (IllegalAccessException failure) { throw new IllegalArgumentException("Cannot read parameter", failure); }
        }
        return new Values(object.getClass().getName(), pins, arrays, maps, sets, structures, selections);
    }
    private static Map<String, String> readMap(Object value) {
        if (value == null) return null;
        // Exact JDK container classes only. A JDK wrapper is not proof of the delegate's provenance.
        if (!(value instanceof Map<?, ?> map) || !STRING_MAP_CLASSES.contains(value.getClass().getName())
                || value.getClass().getModule() != Object.class.getModule() || map.size() > MAX_ARRAY) {
            throw new IllegalArgumentException("Unsupported configuration string map");
        }
        var entries = new TreeMap<String, String>();
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || (entry.getValue() != null && !(entry.getValue() instanceof String))) {
                throw new IllegalArgumentException("Non-string configuration map entry");
            }
            entries.put(key, (String)entry.getValue());
        }
        return entries;
    }
    static String encode(Class<?> type, Object value) {
        if (value == null) return null;
        if (type == double.class) return HexFormat.of().toHexDigits(Double.doubleToRawLongBits((double)value));
        if (type == float.class) return HexFormat.of().toHexDigits(Float.floatToRawIntBits((float)value));
        if (type == char.class) return Integer.toString((char)value);
        if (type.isEnum()) return ((Enum<?>)value).name();
        return value.toString(); // Exact primitive wrappers/String only; no arbitrary native toString.
    }
    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override protected List<Field> computeValue(Class<?> type) {
            var fields = new ArrayList<Field>();
            for (Class<?> current = type; current != Object.class; current = current.getSuperclass()) {
                NativeBindingContext.sameArtifact(current);
                for (var field : current.getDeclaredFields()) {
                    int modifiers = field.getModifiers();
                    if (Modifier.isStatic(modifiers) || field.isSynthetic()) continue;
                    if (!(Modifier.isFinal(modifiers) && scalar(field.getType())) && !arrayParameter(field) && !mapParameter(field) && !setParameter(field) && !NativeParameterObjects.parameter(field) && !NativeSensorSelection.parameter(field)) continue;
                    if (field.getType().isEnum()) NativeBindingContext.sameArtifact(field.getType());
                    if (!field.trySetAccessible()) throw new IllegalArgumentException("Inaccessible native parameter");
                    fields.add(field);
                }
            }
            fields.sort(Comparator.comparing(f -> f.getDeclaringClass().getName() + "#" + f.getName()));
            if (fields.size() > MAX_FIELDS) throw new IllegalArgumentException("Bounded native parameter fields");
            return List.copyOf(fields);
        }
    };
    // Audited constructor/config arrays on the pinned 0.7.7 JAR (class bytes unchanged from 0.7.4). Never infer immutability from final alone.
    private record ArrayDeclaration(String type, boolean finalField) { }
    private static final Map<String, ArrayDeclaration> CONFIG_ARRAYS = configurationArrays();
    private static final Set<String> CONFIG_MAPS = Set.of(
            "com.hypixel.hytale.server.npc.role.Role#interactionVars",
            "com.hypixel.hytale.server.npc.corecomponents.combat.ActionAttack#interactionVars");
    private static final Map<String, String> CONFIG_SETS = Map.of(
            "com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterAttitude#attitudes", "com.hypixel.hytale.server.core.asset.type.attitude.Attitude",
            "com.hypixel.hytale.server.npc.corecomponents.movement.SensorNav#navStates", "com.hypixel.hytale.server.npc.movement.NavState");
    private static final Set<String> STRING_MAP_CLASSES = Set.of("java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap",
            "java.util.ImmutableCollections$Map1", "java.util.ImmutableCollections$MapN", "java.util.Collections$EmptyMap", "java.util.Collections$SingletonMap",
            "java.util.Collections$UnmodifiableMap");
    static boolean arrayParameter(Field field) {
        var expected = CONFIG_ARRAYS.get(field.getDeclaringClass().getName() + "#" + field.getName());
        if (expected == null) return false;
        if (!field.getType().getTypeName().equals(expected.type) || Modifier.isFinal(field.getModifiers()) != expected.finalField || Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("Configuration array declaration changed");
        }
        return true;
    }
    static boolean mapParameter(Field field) {
        if (!CONFIG_MAPS.contains(field.getDeclaringClass().getName() + "#" + field.getName())) return false;
        requireGeneric(field, Map.class, String.class.getName(), String.class.getName());
        return true;
    }
    static boolean setParameter(Field field) {
        var enumType = CONFIG_SETS.get(field.getDeclaringClass().getName() + "#" + field.getName());
        if (enumType == null) return false;
        requireGeneric(field, EnumSet.class, enumType);
        return true;
    }
    private static void requireGeneric(Field field, Class<?> rawType, String... arguments) {
        if (field.getType() != rawType || !Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(field.getModifiers())
                || !(field.getGenericType() instanceof ParameterizedType generic)
                || !Arrays.stream(generic.getActualTypeArguments()).map(java.lang.reflect.Type::getTypeName).toList().equals(List.of(arguments))) {
            throw new IllegalArgumentException("Configuration container declaration changed");
        }
    }
    private static Map<String, ArrayDeclaration> configurationArrays() {
        var fields = new TreeMap<String, ArrayDeclaration>(); String npc = "com.hypixel.hytale.server.npc.";
        allow(fields, npc + "corecomponents.ActionWithDelay", "double[]", "delayRange");
        allow(fields, npc + "corecomponents.DeferrableAction", "double[]", "delayRange");
        allow(fields, npc + "corecomponents.combat.ActionAttack", "double[]", "aimingTimeRange", "attackPauseRange");
        allow(fields, npc + "corecomponents.entity.SensorCount", "int[]", "includeGroups", "excludeGroups");
        allow(fields, npc + "corecomponents.entity.filters.EntityFilterNPCGroup", "int[]", "includeGroups", "excludeGroups");
        allow(fields, npc + "corecomponents.movement.BodyMotionMaintainDistance", "double[]", "initialDesiredDistanceRange", "strafingDurationRange", "strafingFrequencyRange");
        allow(fields, npc + "corecomponents.movement.BodyMotionMoveAway", "double[]", "holdDirectionDurationRange");
        allow(fields, npc + "corecomponents.movement.BodyMotionWanderBase", "byte[]", "preOrderedDirections");
        allow(fields, npc + "corecomponents.utility.ActionResetInstructions", "int[]", "instructions");
        allow(fields, npc + "role.Role", "java.lang.String[]", "flockSpawnTypes", "flockAllowedRoles", "hotbarItems", "offHandItems");
        allow(fields, npc + "role.Role", "float[]", "headPitchAngleRange");
        fields.put(npc + "role.Role#armor", new ArrayDeclaration("java.lang.String[]", false));
        allow(fields, "com.hypixel.hytale.server.flock.corecomponents.EntityFilterFlock", "int[]", "size");
        return Map.copyOf(fields);
    }
    private static void allow(Map<String, ArrayDeclaration> fields, String owner, String type, String... names) {
        for (String name : names) {
            if (fields.put(owner + "#" + name, new ArrayDeclaration(type, true)) != null) throw new AssertionError("Duplicate configuration field");
        }
    }
    private static String primitiveZero(String type) {
        return switch (type) { case "boolean" -> "false"; case "float" -> "00000000"; case "double" -> "0000000000000000"; default -> "0"; };
    }
    private static boolean scalar(Class<?> type) { return type.isPrimitive() || type == String.class || type.isEnum(); }
    private static String typeName(Class<?> type) { return type.isEnum() ? "enum/" + type.getName() : type.getName(); }
    private static boolean className(String value) { return value != null && value.length() <= 512 && value.matches("[A-Za-z0-9_.$]+"); }
    private static boolean scalarType(String value) {
        return value != null && (Set.of("boolean", "byte", "short", "int", "long", "char", "float", "double", "java.lang.String").contains(value)
                || (value.startsWith("enum/") && className(value.substring(5))));
    }
    private static void canonicalInteger(String text, long value) { if (!Long.toString(value).equals(text)) throw new IllegalArgumentException("Noncanonical integer pin"); }
}
