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
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.messaging.BeaconSupport;
import com.hypixel.hytale.server.npc.corecomponents.IEntityFilter;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector;
import com.hypixel.hytale.server.npc.corecomponents.SensorBase;
import com.hypixel.hytale.server.npc.corecomponents.SensorWithEntityFilters;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorBeacon;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntity;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntityBase;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorPlayer;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorTarget;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorAnd;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorMany;
import com.hypixel.hytale.server.npc.corecomponents.utility.SensorOr;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.instructions.Sensor;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.systems.RoleSystems;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
            plugin.getLogger().atWarning().log("Genesis camouflage sensor filters unavailable: native NPC sensor pins did not match");
            return;
        }
        plugin.getEntityStoreRegistry().registerSystem(this);
        plugin.getEntityStoreRegistry().registerSystem(new NpcRemoval());
    }

    @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }
    @Override public boolean isParallel(int archetypeIndex, int size) { return false; }

    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, BushCamouflage.EquipmentTick.class),
                new SystemDependency<>(Order.BEFORE, RoleSystems.BehaviourTickSystem.class));
    }

    @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                               CommandBuffer<EntityStore> buffer) {
        if (closed || !camouflage.hasWearers(store)) return;
        var npc = chunk.getComponent(index, NPCComponent.getComponentType());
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
            bindTree(root, camouflage, patches, store.getComponent(ref, BeaconSupport.getComponentType()),
                    store.getComponent(ref, MarkedEntitySupport.getComponentType()));
        } catch (IllegalAccessException | RuntimeException failure) {
            patches.forEach(Patch::restore);
            patches.clear();
            plugin.getLogger().atWarning().withCause(failure).log("Genesis could not bind camouflage for %s", npc.getRoleName());
        }
        worldBindings.put(ref, new Binding(root, patches));
        if (reportBindings && !patches.isEmpty() && reportedRoles.add(npc.getRoleName())) {
            plugin.getLogger().atInfo().log("Genesis camouflage bound %s: %s sensors",
                    npc.getRoleName(), patches.size());
        }
    }

    private static void bindTree(Instruction root, BushCamouflage camouflage, List<Patch> patches,
                                 BeaconSupport beacons, MarkedEntitySupport marked)
            throws IllegalAccessException {
        // Instruction#getComponent mixes actions, motions and children; use the pinned child array.
        Set<Instruction> instructions = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Sensor> sensors = Collections.newSetFromMap(new IdentityHashMap<>());
        var pending = new ArrayList<Instruction>();
        pending.add(root);
        while (!pending.isEmpty()) {
            var instruction = pending.removeLast();
            if (!instructions.add(instruction)) continue;
            var sensor = instruction.getSensor();
            var replacement = bindSensor(sensor, camouflage, sensors, patches, beacons, marked);
            if (replacement != sensor) {
                FIELDS.instructionSensor().set(instruction, replacement);
                patches.add(new InstructionSensorPatch(instruction, sensor, replacement));
            }
            Collections.addAll(pending, (Instruction[]) FIELDS.children().get(instruction));
        }
    }

    private static Sensor bindSensor(Sensor sensor, BushCamouflage camouflage, Set<Sensor> visited,
                                     List<Patch> patches, BeaconSupport beacons, MarkedEntitySupport marked)
            throws IllegalAccessException {
        if (sensor != null && sensor.getClass() == SensorBeacon.class && beacons != null) {
            int message = FIELDS.beaconMessage().getInt(sensor);
            double range = FIELDS.beaconRange().getDouble(sensor);
            if (beacons.getMessageSlots() != null && message >= 0 && message < beacons.getMessageSlots().length
                    && "Flock_Attack".equals(beacons.getMessageTextForIndex(message)) && range > 0 && Double.isFinite(range)) {
                return new BushFlockSensor((SensorBeacon) sensor, new BushDetectionFilter(camouflage, range, false),
                        message, FIELDS.beaconConsume().getBoolean(sensor), FIELDS.once().getBoolean(sensor));
            }
        }
        if (sensor == null || !visited.add(sensor)) return sensor;
        if (sensor.getClass() == SensorAnd.class || sensor.getClass() == SensorOr.class) {
            var children = (Sensor[]) FIELDS.sensorChildren().get(sensor);
            for (int i = 0; i < children.length; i++) {
                var child = children[i];
                var replacement = bindSensor(child, camouflage, visited, patches, beacons, marked);
                if (replacement != child) {
                    children[i] = replacement;
                    patches.add(new NestedSensorPatch(children, i, child, replacement));
                }
            }
            return sensor;
        }
        if (sensor instanceof SensorTarget target && sensor.getClass() == SensorTarget.class) {
            bindTrackingFilter(target, FIELDS.targetSlot().getInt(target), camouflage, patches);
            return sensor;
        }
        // Inverted conditions and custom sensor subclasses are not acquisition hooks.
        if (!(sensor.getClass() == SensorPlayer.class
                || sensor.getClass() == SensorEntity.class && ((SensorEntity) sensor).isGetPlayers())) return sensor;
        var entitySensor = (SensorEntityBase) sensor;
        if (FIELDS.onlyLocked().getBoolean(entitySensor)) {
            bindTrackingFilter(entitySensor, FIELDS.lockedTargetSlot().getInt(entitySensor), camouflage, patches);
            return sensor;
        }

        var collector = FIELDS.collector().get(entitySensor);
        if (!(collector != null && collector.getClass() == CombatTargetCollector.class)
                && !(collector == ISensorEntityCollector.DEFAULT && acquiresDefaultTarget(entitySensor, marked))) return sensor;

        double range = FIELDS.range().getDouble(entitySensor);
        if (range <= 0 || !Double.isFinite(range)) return sensor;
        var filter = new BushDetectionFilter(camouflage, range, FIELDS.projected().getBoolean(entitySensor));
        addFilter(entitySensor, filter, patches);
        return sensor;
    }

    private static void bindTrackingFilter(SensorWithEntityFilters sensor, int slot,
                                           BushCamouflage camouflage, List<Patch> patches) throws IllegalAccessException {
        if (slot >= 0) addFilter(sensor, new BushDetectionFilter(camouflage, slot), patches);
    }

    private static boolean acquiresDefaultTarget(SensorEntityBase sensor, MarkedEntitySupport marked)
            throws IllegalAccessException {
        if (marked == null || !FIELDS.lockOn().getBoolean(sensor) || FIELDS.lockRebind().getBoolean(sensor)) return false;
        int slot = FIELDS.lockedTargetSlot().getInt(sensor);
        return slot >= 0 && slot < marked.getMarkedEntitySlotCount()
                && MarkedEntitySupport.DEFAULT_TARGET_SLOT.equals(marked.getSlotName(slot));
    }

    private static void addFilter(SensorWithEntityFilters sensor, BushDetectionFilter filter, List<Patch> patches)
            throws IllegalAccessException {
        var filters = (IEntityFilter[]) FIELDS.filters().get(sensor);
        for (var existing : filters) {
            if (existing instanceof BushDetectionFilter) return;
        }
        var replacement = Arrays.copyOf(filters, filters.length + 1);
        filter.setContext(sensor, filters.length);
        replacement[filters.length] = filter;
        FIELDS.filters().set(sensor, replacement);
        patches.add(new FilterPatch(sensor, filters, replacement, filter));
    }

    private interface Patch {
        void restore();
    }

    private record InstructionSensorPatch(Instruction instruction, Sensor original, Sensor replacement) implements Patch {
        @Override public void restore() {
            try {
                if (FIELDS.instructionSensor().get(instruction) == replacement) {
                    FIELDS.instructionSensor().set(instruction, original);
                }
            } catch (IllegalAccessException failure) {
                throw new IllegalStateException("Pinned NPC instruction sensor became inaccessible", failure);
            }
        }
    }

    private record NestedSensorPatch(Sensor[] children, int index, Sensor original, Sensor replacement) implements Patch {
        @Override public void restore() {
            if (children[index] == replacement) children[index] = original;
        }
    }

    private record FilterPatch(SensorWithEntityFilters sensor, IEntityFilter[] original, IEntityFilter[] replacement,
                               BushDetectionFilter added) implements Patch {
        @Override public void restore() {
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
        @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }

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
            if (store.isInThread()) {
                restore.run();
            } else if (world.isAlive()) {
                world.execute(restore);
            } else {
                bindings.remove(store, worldBindings);
            }
        });
    }

    private record Fields(Field children, Field filters, Field range, Field projected, Field collector,
                          Field onlyLocked, Field lockOn, Field lockRebind, Field lockedTargetSlot, Field targetSlot, Field instructionSensor,
                          Field sensorChildren, Field beaconMessage, Field beaconRange, Field beaconConsume, Field once) {
        static Fields open() {
            try {
                if (!pinned(Instruction.class, "76910884bd2a85d7fd5babbca5776ae3a1544cb334ee498e987b8e363ff0b545")
                        || !pinned(SensorMany.class, "4155b2bb1495886a44e20a31d2c52ff60bac44a01af1998e9fa22c849583f200")
                        || !pinned(SensorAnd.class, "45b38a20e4726bab2ebefe9d407b851a5a8b98813ca9cc6aec4a8e396450df70")
                        || !pinned(SensorOr.class, "6eb6223d3e697eda3f6cf9f37ca19ea4079335c6f383609237373602704fc34d")
                        || !pinned(SensorWithEntityFilters.class, "01ed3979963b20a884dd7122bfc16b30de73dad6d7110b14d37b07b63a5c9332")
                        || !pinned(SensorEntityBase.class, "48e45f9fe319bd3bb1d8352a464cd821822415bb60e0c64965181a0af2e54504")
                        || !pinned(SensorEntity.class, "ed0b1f9a7d81e89ba3d810321a933bb62a0323cf9106e30c9b80e7a0736a2e31")
                        || !pinned(SensorPlayer.class, "f078c586ae1ffa2ec922ac0db123b0240d9a31f91a8ee0dcf4f9453173fc1409")
                        || !pinned(SensorTarget.class, "cf37a32ca4048f78fe942603a2faa97b598cddc652860f72231e4cf231a5a84a")
                        || !pinned(SensorBeacon.class, "4d0d93f634c9ecb1747e9c4ae4a9456f57fa37849c75f9aa52fb65d2d804edd0")
                        || !pinned(SensorBase.class, "566e96742261612568c227abfccd74512c8d6fcafff169211beb738e0c22c6e6")
                        || !pinned(CombatTargetCollector.class, "03f1966e27f6332933171447045d11be74b13dbe9be69a061f4029c18bfbbf28")) return null;
                return new Fields(field(Instruction.class, "instructionList"), field(SensorWithEntityFilters.class, "filters"),
                        field(SensorEntityBase.class, "range"), field(SensorEntityBase.class, "useProjectedDistance"),
                        field(SensorEntityBase.class, "collector"), field(SensorEntityBase.class, "onlyLockedTarget"),
                        field(SensorEntityBase.class, "lockOnTarget"), field(SensorEntityBase.class, "lockRebind"),
                        field(SensorEntityBase.class, "lockedTargetSlot"),
                        field(SensorTarget.class, "targetSlot"), field(Instruction.class, "sensor"),
                        field(SensorMany.class, "sensors"), field(SensorBeacon.class, "messageIndex"),
                        field(SensorBeacon.class, "range"), field(SensorBeacon.class, "consume"),
                        field(SensorBase.class, "once"));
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
