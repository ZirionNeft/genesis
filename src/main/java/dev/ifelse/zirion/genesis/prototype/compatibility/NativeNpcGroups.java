package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.builtin.tagset.TagSetPlugin;
import com.hypixel.hytale.builtin.tagset.config.NPCGroup;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderManager;
import it.unimi.dsi.fastutil.ints.*;
import org.bson.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.function.IntFunction;

/** Effective membership of NPC groups referenced by audited node arrays. Not a complete role/asset binding or a reload lease. */
final class NativeNpcGroups {
    static final int MAX_GROUPS = 256, MAX_MEMBERS = 4096, MAX_TOTAL_MEMBERS = 65536;
    private static final Set<String> REFERENCES = Set.of(
            "com.hypixel.hytale.server.npc.corecomponents.entity.SensorCount#includeGroups",
            "com.hypixel.hytale.server.npc.corecomponents.entity.SensorCount#excludeGroups",
            "com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterNPCGroup#includeGroups",
            "com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterNPCGroup#excludeGroups");
    private NativeNpcGroups() { }

    enum Kind { BUILDER, PLAYER, SELF }
    record Member(int index, Kind kind, String name) {
        Member {
            if (index < 0 || index > 65535 || kind == null || !symbol(name)) throw new IllegalArgumentException("Invalid NPC group member");
            // Audited special IDs in the pinned native BuilderManager; these are not gameplay defaults.
            if ((kind == Kind.PLAYER && (index != 0 || !name.equals("Player")))
                    || (kind == Kind.SELF && (index != 1 || !name.equals("Self")))
                    || (kind == Kind.BUILDER && (index < 2 || name.equals("Player") || name.equals("Self")))) throw new IllegalArgumentException("Invalid special NPC group member");
        }
    }
    record Group(int index, String id, Map<Integer, Member> members) {
        Group {
            members = Collections.unmodifiableMap(new TreeMap<>(members));
            if (index < 0 || index > 65535 || !symbol(id) || members.size() > MAX_MEMBERS) throw new IllegalArgumentException("Invalid/bounded NPC group");
            var names = new HashSet<String>();
            for (var entry : members.entrySet()) {
                if (entry.getValue() == null || entry.getKey() != entry.getValue().index || !names.add(entry.getValue().name)) throw new IllegalArgumentException("NPC group member identity mismatch");
            }
        }
        BsonDocument bson() {
            return new BsonDocument("Index", new BsonInt32(index)).append("Id", new BsonString(id))
                    .append("Members", new BsonArray(members.values().stream().map(m -> new BsonDocument("Index", new BsonInt32(m.index))
                            .append("Kind", new BsonString(m.kind.name())).append("Name", new BsonString(m.name))).toList()));
        }
        static Group decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "Index", "Id", "Members");
            var entries = doc.getArray("Members"); if (entries.size() > MAX_MEMBERS) throw new IllegalArgumentException("NPC group member bounds");
            var members = new TreeMap<Integer, Member>();
            for (var entry : entries) {
                var m = entry.asDocument(); NativeTransitionGraph.keys(m, "Index", "Kind", "Name");
                var member = new Member(m.getInt32("Index").getValue(), Kind.valueOf(m.getString("Kind").getValue()), m.getString("Name").getValue());
                if (members.put(member.index, member) != null) throw new IllegalArgumentException("Duplicate NPC group member");
            }
            return new Group(doc.getInt32("Index").getValue(), doc.getString("Id").getValue(), members);
        }
    }
    static Set<Integer> references(Map<String, NativeParameterPins.Values> objects) {
        var result = new TreeSet<Integer>();
        for (var values : objects.values()) {
            for (var array : values.arrays()) {
                if (!REFERENCES.contains(array.key())) continue;
                if (!array.type().equals("int[]")) throw new IllegalArgumentException("NPC group reference type changed");
                if (array.elements() != null) for (var value : array.elements()) {
                    int index = Integer.parseInt(value);
                    if (index < 0 || index > 65535) throw new IllegalArgumentException("Unsupported NPC group reference");
                    result.add(index);
                }
            }
        }
        if (result.size() > MAX_GROUPS) throw new IllegalArgumentException("Too many referenced NPC groups");
        return Collections.unmodifiableSet(result);
    }
    static void validate(Map<String, NativeParameterPins.Values> objects, Map<Integer, Group> groups) {
        if (groups.size() > MAX_GROUPS || !references(objects).equals(groups.keySet())
                || groups.values().stream().mapToInt(g -> g.members.size()).sum() > MAX_TOTAL_MEMBERS) throw new IllegalArgumentException("Incomplete/bounded NPC group definitions");
        var ids = new HashSet<String>();
        groups.forEach((index, group) -> {
            if (index != group.index || !ids.add(group.id)) throw new IllegalArgumentException("NPC group index/identity mismatch");
        });
    }
    static Map<Integer, Group> read(NativeTimerCheckpoint.VerifiedArtifact artifact, Set<Integer> references) {
        Objects.requireNonNull(artifact);
        if (references.isEmpty()) return Map.of();
        var plugin = NPCPlugin.get();
        if (plugin == null || TagSetPlugin.get() == null) throw new IllegalArgumentException("NPC group registries unavailable");
        var assets = NPCGroup.getAssetMap(); var lookup = TagSetPlugin.get(NPCGroup.class); var table = Access.TABLE.get(lookup);
        var builderManager = plugin.getBuilderManager(); var symbols = builderManager.getNameToIndexMap();
        if (symbols.size() > 65536 || BuilderManager.getPlayerGroupID() != 0 || BuilderManager.getSelfGroupID() != 1) throw new IllegalArgumentException("NPC symbol registry changed");
        var names = new HashMap<Integer, String>();
        symbols.forEach((name, index) -> { if (names.put(index, name) != null) throw new IllegalArgumentException("Aliased NPC symbol index"); });
        var selectedAssets = new TreeMap<Integer, NPCGroup>();
        var result = capture(artifact, references, lookup, index -> {
            var asset = assets.getAsset(index);
            if (asset == null || asset.getClass() != NPCGroup.class || assets.getIndex(asset.getId()) != index) throw new IllegalArgumentException("Missing/unknown NPC group asset");
            NativeBindingContext.sameArtifact(asset.getClass()); selectedAssets.put(index, asset); return asset.getId();
        }, index -> switch (index) {
            case 0 -> new Member(0, Kind.PLAYER, "Player");
            case 1 -> new Member(1, Kind.SELF, "Self");
            default -> new Member(index, Kind.BUILDER, names.get(index));
        });
        if (NPCPlugin.get() != plugin || plugin.getBuilderManager() != builderManager || NPCGroup.getAssetMap() != assets
                || TagSetPlugin.get(NPCGroup.class) != lookup || Access.TABLE.get(lookup) != table
                || !symbols.equals(builderManager.getNameToIndexMap())) throw new IllegalArgumentException("NPC group registries changed during capture");
        selectedAssets.forEach((index, asset) -> {
            if (assets.getAsset(index) != asset || !result.get(index).id.equals(asset.getId()) || assets.getIndex(asset.getId()) != index) throw new IllegalArgumentException("NPC group asset changed during capture");
        });
        return result;
    }
    /** Copies one native flattened table. Separate sources allow isolated native fixtures without installing a global plugin. */
    static Map<Integer, Group> capture(NativeTimerCheckpoint.VerifiedArtifact artifact, Set<Integer> references, TagSetPlugin.TagSetLookup lookup,
                                       IntFunction<String> ids, IntFunction<Member> symbols) {
        Objects.requireNonNull(artifact); Objects.requireNonNull(ids); Objects.requireNonNull(symbols);
        if (lookup == null || lookup.getClass() != TagSetPlugin.TagSetLookup.class || references.size() > MAX_GROUPS) throw new IllegalArgumentException("Unknown/bounded NPC group lookup");
        var table = Access.TABLE.get(lookup);
        if (table == null || table.getClass() != Access.TABLE_CLASS) throw new IllegalArgumentException("Unknown NPC group table");
        var groups = new TreeMap<Integer, Group>(); int total = 0;
        for (int index : new TreeSet<>(references)) {
            var set = ((Int2ObjectMap<?>)table).get(index);
            if (set == null || set.getClass() != IntOpenHashSet.class || ((IntOpenHashSet)set).size() > MAX_MEMBERS) throw new IllegalArgumentException("Missing/unknown NPC group membership");
            var members = new TreeMap<Integer, Member>();
            for (int memberIndex : ((IntOpenHashSet)set).toIntArray()) {
                var member = Objects.requireNonNull(symbols.apply(memberIndex));
                if (member.index != memberIndex) throw new IllegalArgumentException("NPC member symbol index changed");
                members.put(memberIndex, member);
            }
            var group = new Group(index, ids.apply(index), members); total += group.members.size();
            if (total > MAX_TOTAL_MEMBERS) throw new IllegalArgumentException("NPC group aggregate bounds");
            groups.put(index, group);
        }
        if (Access.TABLE.get(lookup) != table) throw new IllegalArgumentException("NPC group table changed during capture");
        return Collections.unmodifiableMap(groups);
    }
    private static boolean symbol(String value) {
        return value != null && !value.isBlank() && value.length() <= 256 && value.chars().noneMatch(Character::isISOControl);
    }
    private static final class Access {
        static final Class<?> TABLE_CLASS = Int2ObjectMaps.unmodifiable(new Int2ObjectOpenHashMap<>()).getClass();
        static final VarHandle TABLE;
        static {
            try {
                var type = TagSetPlugin.TagSetLookup.class; NativeBindingContext.sameArtifact(type);
                var fields = Arrays.stream(type.getDeclaredFields()).filter(f -> !Modifier.isStatic(f.getModifiers())).toList();
                if (fields.size() != 1 || !fields.getFirst().getName().equals("flattenedSets") || fields.getFirst().getType() != Int2ObjectMap.class
                        || fields.getFirst().getModifiers() != Modifier.PRIVATE) throw new IllegalArgumentException("NPC group lookup declaration changed");
                TABLE = MethodHandles.privateLookupIn(type, MethodHandles.lookup()).findVarHandle(type, "flattenedSets", Int2ObjectMap.class);
            } catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
        }
    }
}
