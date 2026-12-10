package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.protocol.Color;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.protocol.EntityPart;
import com.hypixel.hytale.protocol.ModelParticle;
import org.bson.*;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/** Closed read-only value shapes for two audited particle configuration fields. No runtime object graph copying. */
final class NativeParameterObjects {
    private static final int MAX_ARRAY = 1024;
    private static final String PARTICLES = ModelParticle.class.getName() + "[]";
    private static final String OWNER = "com.hypixel.hytale.server.npc.corecomponents.audiovisual.ActionSpawnParticles";
    private NativeParameterObjects() { }

    private record Child(Class<?> declaration, Class<?> valueType) { }
    private record Shape(Class<?> type, Map<String, Class<?>> fields, Map<String, Child> children) { }
    private static final Map<String, Shape> SHAPES = shapes();

    /** Values contain scalar strings and immutable child values only, never native references or BSON objects. */
    record Value(String type, Map<String, String> fields, Map<String, Value> children) {
        Value {
            var shape = shape(type);
            fields = Collections.unmodifiableMap(new TreeMap<>(fields));
            children = Collections.unmodifiableMap(new TreeMap<>(children));
            if (!fields.keySet().equals(shape.fields.keySet()) || !children.keySet().equals(shape.children.keySet())) {
                throw new IllegalArgumentException("Object parameter shape changed");
            }
            for (var entry : shape.fields.entrySet()) {
                var fieldType = entry.getValue();
                new NativeParameterPins.Pin(type, entry.getKey(), fieldType.isEnum() ? "enum/" + fieldType.getName() : fieldType.getName(), fields.get(entry.getKey()));
            }
            for (var entry : shape.children.entrySet()) {
                var child = children.get(entry.getKey());
                if (child != null && !child.type.equals(entry.getValue().valueType.getName())) throw new IllegalArgumentException("Object parameter child type changed");
            }
        }
        int elementCount() { return fields.size() + children.values().stream().filter(Objects::nonNull).mapToInt(Value::elementCount).sum(); }
        BsonDocument bson() {
            var scalarDoc = new BsonDocument();
            fields.forEach((key, value) -> scalarDoc.put(key, value == null ? BsonNull.VALUE : new BsonString(value)));
            var childDoc = new BsonDocument();
            children.forEach((key, value) -> childDoc.put(key, value == null ? BsonNull.VALUE : value.bson()));
            return new BsonDocument("Type", new BsonString(type)).append("Fields", scalarDoc).append("Children", childDoc);
        }
        static Value decode(BsonDocument doc, String expectedType) {
            NativeTransitionGraph.keys(doc, "Type", "Fields", "Children");
            if (!expectedType.equals(doc.getString("Type").getValue())) throw new IllegalArgumentException("Unexpected object parameter type");
            var shape = shape(expectedType);
            var scalarDoc = doc.getDocument("Fields"); var childDoc = doc.getDocument("Children");
            if (!scalarDoc.keySet().equals(shape.fields.keySet()) || !childDoc.keySet().equals(shape.children.keySet())) throw new IllegalArgumentException("Object parameter shape changed");
            var fields = new TreeMap<String, String>(); var children = new TreeMap<String, Value>();
            scalarDoc.forEach((key, value) -> fields.put(key, value.isNull() ? null : value.asString().getValue()));
            shape.children.forEach((key, child) -> children.put(key, childDoc.isNull(key) ? null : decode(childDoc.getDocument(key), child.valueType.getName())));
            return new Value(expectedType, fields, children);
        }
    }

    record Pin(String owner, String name, String type, List<Value> values) {
        Pin {
            new NativeParameterPins.Pin(owner, name, "java.lang.String", null);
            boolean vector = Vector3d.class.getName().equals(type);
            if (!vector && !PARTICLES.equals(type)) throw new IllegalArgumentException("Unsupported object parameter type");
            if (values != null) {
                if (values.size() > MAX_ARRAY || (vector && (values.size() != 1 || values.getFirst() == null))) throw new IllegalArgumentException("Object parameter array bounds");
                values = Collections.unmodifiableList(new ArrayList<>(values));
                String expectedType = vector ? type : ModelParticle.class.getName();
                for (var value : values) {
                    if (value != null && !value.type.equals(expectedType)) throw new IllegalArgumentException("Object parameter element type changed");
                }
            }
        }
        String key() { return owner + "#" + name; }
        int elementCount() { return values == null ? 0 : values.stream().mapToInt(v -> v == null ? 1 : 1 + v.elementCount()).sum(); }
        BsonDocument bson() {
            return new BsonDocument("Owner", new BsonString(owner)).append("Name", new BsonString(name)).append("Type", new BsonString(type))
                    .append("Values", values == null ? BsonNull.VALUE : new BsonArray(values.stream().map(v -> v == null ? BsonNull.VALUE : (BsonValue)v.bson()).toList()));
        }
        static Pin decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Owner", "Name", "Type", "Values");
            var type = doc.getString("Type").getValue();
            if (!Vector3d.class.getName().equals(type) && !PARTICLES.equals(type)) throw new IllegalArgumentException("Unsupported object parameter type");
            List<Value> values = null;
            if (!doc.isNull("Values")) {
                var list = doc.getArray("Values");
                if (list.size() > MAX_ARRAY || (Vector3d.class.getName().equals(type) && list.size() != 1)) throw new IllegalArgumentException("Object parameter array bounds");
                String expectedType = PARTICLES.equals(type) ? ModelParticle.class.getName() : type;
                values = list.stream().map(v -> v.isNull() ? null : Value.decode(v.asDocument(), expectedType)).toList();
            }
            return new Pin(doc.getString("Owner").getValue(), doc.getString("Name").getValue(), type, values);
        }
    }

    static boolean parameter(Field field) {
        if (!OWNER.equals(field.getDeclaringClass().getName())) return false;
        String type = switch (field.getName()) { case "offset" -> Vector3d.class.getName(); case "modelParticlesProtocol" -> PARTICLES; default -> null; };
        if (type == null) return false;
        if (!field.getType().getTypeName().equals(type) || !Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(field.getModifiers())) {
            throw new IllegalArgumentException("Object parameter declaration changed");
        }
        return true;
    }
    static Pin read(Field field, Object value) {
        if (!parameter(field)) throw new IllegalArgumentException("Unaudited object parameter");
        List<Value> values = null;
        if (value != null) {
            if (field.getType() == Vector3d.class) {
                values = List.of(readValue(value, Vector3d.class));
            } else {
                if (value.getClass() != ModelParticle[].class || ((ModelParticle[])value).length > MAX_ARRAY) throw new IllegalArgumentException("Object parameter array type/bounds");
                values = Arrays.stream((ModelParticle[])value).map(v -> v == null ? null : readValue(v, ModelParticle.class)).toList();
            }
        }
        return new Pin(field.getDeclaringClass().getName(), field.getName(), field.getType().getTypeName(), values);
    }
    private static Value readValue(Object object, Class<?> expectedType) {
        // In particular, do not call x()/y()/z() on an arbitrary Vector3fc implementation.
        if (object.getClass() != expectedType) throw new IllegalArgumentException("Unsupported object parameter implementation");
        var fields = ACCESS.get(expectedType);
        var shape = shape(expectedType.getName());
        var scalars = new TreeMap<String, String>(); var children = new TreeMap<String, Value>();
        try {
            for (var entry : shape.fields.entrySet()) scalars.put(entry.getKey(), NativeParameterPins.encode(entry.getValue(), fields.get(entry.getKey()).get(object)));
            for (var entry : shape.children.entrySet()) {
                var child = fields.get(entry.getKey()).get(object);
                children.put(entry.getKey(), child == null ? null : readValue(child, entry.getValue().valueType));
            }
        } catch (IllegalAccessException failure) { throw new IllegalArgumentException("Cannot read object parameter", failure); }
        return new Value(expectedType.getName(), scalars, children);
    }
    private static final ClassValue<Map<String, Field>> ACCESS = new ClassValue<>() {
        @Override protected Map<String, Field> computeValue(Class<?> type) {
            NativeBindingContext.sameArtifact(type);
            var shape = shape(type.getName());
            var expected = new TreeMap<>(shape.fields);
            shape.children.forEach((key, child) -> expected.put(key, child.declaration));
            var actual = new TreeMap<String, Class<?>>(); var fields = new TreeMap<String, Field>();
            if (type.getSuperclass() != Object.class) throw new IllegalArgumentException("Object parameter superclass changed");
            for (var field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (field.isSynthetic() || field.getModifiers() != Modifier.PUBLIC) throw new IllegalArgumentException("Object parameter field modifiers changed");
                actual.put(field.getName(), field.getType()); fields.put(field.getName(), field);
                if (field.getType().isEnum()) NativeBindingContext.sameArtifact(field.getType());
            }
            if (!actual.equals(expected)) throw new IllegalArgumentException("Object parameter fields changed");
            return Map.copyOf(fields);
        }
    };
    private static Shape shape(String type) {
        if (type == null) throw new IllegalArgumentException("Missing object parameter type");
        var shape = SHAPES.get(type);
        if (shape == null) throw new IllegalArgumentException("Unsupported object parameter shape");
        return shape;
    }
    private static Map<String, Shape> shapes() {
        var result = new HashMap<String, Shape>();
        for (var shape : List.of(
                new Shape(Vector3d.class, Map.of("x", double.class, "y", double.class, "z", double.class), Map.of()),
                new Shape(Vector3f.class, Map.of("x", float.class, "y", float.class, "z", float.class), Map.of()),
                new Shape(Color.class, Map.of("red", byte.class, "green", byte.class, "blue", byte.class), Map.of()),
                new Shape(Direction.class, Map.of("yaw", float.class, "pitch", float.class, "roll", float.class), Map.of()),
                new Shape(ModelParticle.class, Map.of("systemId", String.class, "scale", float.class, "targetEntityPart", EntityPart.class,
                        "targetNodeName", String.class, "detachedFromModel", boolean.class, "clearParticlesOnRemove", boolean.class),
                        Map.of("color", new Child(Color.class, Color.class), "positionOffset", new Child(Vector3fc.class, Vector3f.class), "rotationOffset", new Child(Direction.class, Direction.class))))) {
            result.put(shape.type.getName(), shape);
        }
        return Map.copyOf(result);
    }
}
