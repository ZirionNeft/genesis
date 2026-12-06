package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.npccombatactionevaluator.corecomponents.CombatTargetCollector;
import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.corecomponents.IEntityFilter;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector;
import com.hypixel.hytale.server.npc.corecomponents.SensorWithEntityFilters;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntity;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntityBase;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorPlayer;
import com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterAttitude;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorAnd;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorMany;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorOr;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.instructions.Sensor;
import com.hypixel.hytale.server.npc.systems.RoleSystems;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Binds the candidate filter to qualified sensors of a live role, on its world thread. */
final class NativeBushDetection extends EntityTickingSystem<EntityStore> implements AutoCloseable {
    private static final Fields FIELDS = Fields.open();
    private final BushCamouflage camouflage;
    private final JavaPlugin plugin;
    private final Map<Store<EntityStore>, Map<Ref<EntityStore>, Binding>> bindings = new ConcurrentHashMap<>();
    private final boolean reportBindings = Boolean.getBoolean("genesis.compatibilityProbe");
    private final Set<String> reportedRoles = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    NativeBushDetection(JavaPlugin plugin, BushCamouflage camouflage) {
        this.plugin = plugin;
        this.camouflage = camouflage;
        if (FIELDS == null) {
            plugin.getLogger().atWarning().log("Genesis passive camouflage unavailable: native NPC sensor pins did not match");
            return;
        }
        plugin.getEntityStoreRegistry().registerSystem(this);
        plugin.getEntityStoreRegistry().registerSystem(new NpcRemoval());
    }

    @Override public Query<EntityStore> getQuery() { return NPCEntity.getComponentType(); }
    @Override public boolean isParallel(int archetypeIndex, int size) { return false; }

    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, BushCamouflage.EquipmentTick.class),
                new SystemDependency<>(Order.BEFORE, RoleSystems.BehaviourTickSystem.class));
    }

    @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                               CommandBuffer<EntityStore> buffer) {
        if (closed || !camouflage.hasWearers(store)) return;
        var npc = chunk.getComponent(index, NPCEntity.getComponentType());
        var role = npc.getRole();
        if (role == null || role.isRoleChangeRequested()) return;
        var root = NativeWildFocus.ordinaryRoot(role);
        if (root == null) return;

        var worldBindings = bindings.computeIfAbsent(store, ignored -> new HashMap<>());
        if (closed) {
            if (worldBindings.isEmpty()) bindings.remove(store, worldBindings);
            return;
        }
        var ref = chunk.getReferenceTo(index);
        var previous = worldBindings.get(ref);
        if (previous != null && previous.root() == root) return;
        if (previous != null) previous.restore();

        var patches = new ArrayList<Patch>();
        try {
            bindTree(root, camouflage, patches);
        } catch (IllegalAccessException | RuntimeException failure) {
            patches.forEach(Patch::restore);
            patches.clear();
            plugin.getLogger().atWarning().withCause(failure).log("Genesis could not bind camouflage for %s", npc.getRoleName());
        }
        worldBindings.put(ref, new Binding(root, patches));
        if (reportBindings && !patches.isEmpty() && reportedRoles.add(npc.getRoleName())) {
            plugin.getLogger().atInfo().log("Genesis passive camouflage bound %s: %s sensors",
                    npc.getRoleName(), patches.size());
        }
    }

    private static void bindTree(Instruction root, BushCamouflage camouflage, List<Patch> patches)
            throws IllegalAccessException {
        // Instruction#getComponent mixes actions, motions and children; use the pinned child array.
        Set<Instruction> instructions = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Sensor> sensors = Collections.newSetFromMap(new IdentityHashMap<>());
        var pending = new ArrayList<Instruction>();
        pending.add(root);
        while (!pending.isEmpty()) {
            var instruction = pending.removeLast();
            if (!instructions.add(instruction)) continue;
            bindSensor(instruction.getSensor(), camouflage, sensors, patches);
            Collections.addAll(pending, (Instruction[]) FIELDS.children().get(instruction));
        }
    }

    private static void bindSensor(Sensor sensor, BushCamouflage camouflage, Set<Sensor> visited, List<Patch> patches)
            throws IllegalAccessException {
        if (sensor == null || !visited.add(sensor)) return;
        if (sensor.getClass() == SensorAnd.class || sensor.getClass() == SensorOr.class) {
            var children = (SensorMany) sensor;
            for (int i = 0; i < children.componentCount(); i++)
                bindSensor((Sensor) children.getComponent(i), camouflage, visited, patches);
            return;
        }
        // Target sensors, inverted conditions and custom sensor subclasses are not acquisition hooks.
        if (!(sensor.getClass() == SensorPlayer.class
                || sensor.getClass() == SensorEntity.class && ((SensorEntity) sensor).isGetPlayers())) return;
        var entitySensor = (SensorEntityBase) sensor;
        if (FIELDS.onlyLocked().getBoolean(entitySensor)) return;

        var filters = (IEntityFilter[]) FIELDS.filters().get(entitySensor);
        var collector = FIELDS.collector().get(entitySensor);
        if (!(collector != null && collector.getClass() == CombatTargetCollector.class)
                && !(collector == ISensorEntityCollector.DEFAULT && FIELDS.lockOn().getBoolean(entitySensor)
                && hostileOnly(filters))) return;

        double range = FIELDS.range().getDouble(entitySensor);
        if (range <= 0 || !Double.isFinite(range)) return;
        for (var existing : filters) if (existing instanceof BushDetectionFilter) return;
        var filter = new BushDetectionFilter(camouflage, range, FIELDS.projected().getBoolean(entitySensor));
        var replacement = Arrays.copyOf(filters, filters.length + 1);
        filter.setContext(entitySensor, filters.length);
        replacement[filters.length] = filter;
        FIELDS.filters().set(entitySensor, replacement);
        patches.add(new Patch(entitySensor, filters, replacement, filter));
    }

    private static boolean hostileOnly(IEntityFilter[] filters) throws IllegalAccessException {
        for (var filter : filters) {
            if (filter.getClass() == EntityFilterAttitude.class
                    && EnumSet.of(Attitude.HOSTILE).equals(FIELDS.attitudes().get(filter))) return true;
        }
        return false;
    }

    private record Patch(SensorEntityBase sensor, IEntityFilter[] original, IEntityFilter[] replacement,
                         BushDetectionFilter added) {
        void restore() {
            try {
                var current = (IEntityFilter[]) FIELDS.filters().get(sensor);
                if (current == replacement) {
                    FIELDS.filters().set(sensor, original);
                } else {
                    // A later patch may own the array. Remove just our filter, preserving its changes.
                    for (int i = 0; i < current.length; i++) {
                        if (current[i] != added) continue;
                        var remaining = Arrays.copyOf(current, current.length - 1);
                        System.arraycopy(current, i + 1, remaining, i, current.length - i - 1);
                        FIELDS.filters().set(sensor, remaining);
                        break;
                    }
                }
            } catch (IllegalAccessException failure) {
                throw new IllegalStateException("Pinned NPC sensor filter array became inaccessible", failure);
            }
        }
    }

    private record Binding(Instruction root, List<Patch> patches) {
        void restore() { patches.forEach(Patch::restore); }
    }

    private final class NpcRemoval extends RefSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return NPCEntity.getComponentType(); }

        @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store,
                                            CommandBuffer<EntityStore> buffer) {}

        @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store,
                                             CommandBuffer<EntityStore> buffer) {
            var worldBindings = bindings.get(store);
            if (worldBindings == null) return;
            var binding = worldBindings.remove(ref);
            if (binding != null) binding.restore();
            if (worldBindings.isEmpty()) bindings.remove(store, worldBindings);
        }
    }

    @Override public void close() {
        closed = true;
        bindings.forEach((store, worldBindings) -> {
            var world = store.getExternalData().getWorld();
            Runnable restore = () -> {
                worldBindings.values().forEach(Binding::restore);
                bindings.remove(store, worldBindings);
            };
            if (store.isInThread()) restore.run();
            else if (world.isAlive()) world.execute(restore);
            else bindings.remove(store, worldBindings);
        });
    }

    private record Fields(Field children, Field filters, Field range, Field projected, Field collector,
                          Field onlyLocked, Field lockOn, Field attitudes) {
        static Fields open() {
            try {
                if (!pinned(Instruction.class, "26942dfda03058ec77e3ff00aa169bdff02e8607768d9e2771a21b0fe0d515cd")
                        || !pinned(SensorMany.class, "f924e73c311bbe325ea497dfefe06f2c5dc92f9f0a3cef5c8ef392c682e175a1")
                        || !pinned(SensorAnd.class, "45b38a20e4726bab2ebefe9d407b851a5a8b98813ca9cc6aec4a8e396450df70")
                        || !pinned(SensorOr.class, "6eb6223d3e697eda3f6cf9f37ca19ea4079335c6f383609237373602704fc34d")
                        || !pinned(SensorWithEntityFilters.class, "23275bea648f52d604f2baa339ccf3a23f46f6918c114963abf0aff34a83c4d2")
                        || !pinned(SensorEntityBase.class, "8c7136f341184581d5fa1d364bc4d635e4be3a4ebe256763d030aa66a73fad37")
                        || !pinned(SensorEntity.class, "ed0b1f9a7d81e89ba3d810321a933bb62a0323cf9106e30c9b80e7a0736a2e31")
                        || !pinned(SensorPlayer.class, "f078c586ae1ffa2ec922ac0db123b0240d9a31f91a8ee0dcf4f9453173fc1409")
                        || !pinned(CombatTargetCollector.class, "03f1966e27f6332933171447045d11be74b13dbe9be69a061f4029c18bfbbf28")
                        || !pinned(EntityFilterAttitude.class, "95de6cfa6ac1bf6396804c02316bb3cc4bdff4779fd0173f0edba87827d62e18")) return null;
                return new Fields(field(Instruction.class, "instructionList"), field(SensorWithEntityFilters.class, "filters"),
                        field(SensorEntityBase.class, "range"), field(SensorEntityBase.class, "useProjectedDistance"),
                        field(SensorEntityBase.class, "collector"), field(SensorEntityBase.class, "onlyLockedTarget"),
                        field(SensorEntityBase.class, "lockOnTarget"), field(EntityFilterAttitude.class, "attitudes"));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }

        private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
            var field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) throw new IllegalAccessException(field.toString());
            return field;
        }

        private static boolean pinned(Class<?> type, String expected) throws Exception {
            try (var bytes = type.getResourceAsStream(type.getSimpleName() + ".class")) {
                return bytes != null && expected.equals(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes())));
            }
        }
    }
}
