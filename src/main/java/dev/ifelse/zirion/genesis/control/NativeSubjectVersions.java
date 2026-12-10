package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.RefChangeSystem;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeferredCorpseRemoval;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.modules.entitystats.asset.DefaultEntityStatTypes;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Gate;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.StateVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.*;

/** Live contact target and native reservation evidence. Reads and ECS callbacks run on the world executor. */
final class NativeSubjectVersions implements AutoCloseable {
    record Reading(Optional<StateVersion> version, Gate available, Gate unreserved) {}
    private record Baseline(NpcIdentity identity, NPCComponent npc, UUIDComponent uuid, EntityStatMap stats,
                            Object role, ReservationFence reservation, Reading reading) {}

    private static final Reading UNAVAILABLE = new Reading(Optional.empty(), Gate.BLOCKED, Gate.UNKNOWN);
    private static final Reading UNKNOWN = new Reading(Optional.empty(), Gate.UNKNOWN, Gate.UNKNOWN);
    private static final Map<Class<?>, String> PINS = Map.of(
            NPCComponent.class, "5defafd754bfd06ec784a9b854689a5f31349232b69074f7b85e0981af51d4cc",
            Store.class, "0b1b4f7db8b2701963b5407fdb8e52263580fbd0c49d96dad2f920fc878d0082",
            Ref.class, "cea38c853d4ff6c0c0bbd762dc1a6ce7e8a684a7b37ecffac0dd8f6da8414ca7",
            EntityStore.class, "2b872b75996253a378893be29754fdda7676b381bda54afa07a879b0af98fd96");

    private final UUID epoch = UUID.randomUUID();
    private final LinkedHashMap<Ref<EntityStore>, Baseline> retained = new LinkedHashMap<>();
    private long revision;
    private boolean closed;
    private volatile Field reservationField;

    void install(JavaPlugin plugin) {
        var field = verifyReservationField();
        if (field == null) {
            plugin.getLogger().atWarning().log("Genesis native subject versions unavailable");
            return;
        }
        var registry = plugin.getEntityStoreRegistry();
        registry.registerSystem(new RefSystem<EntityStore>() {
            @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }
            @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
                invalidate(ref);
            }
            @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
                invalidate(ref);
            }
        });
        registry.registerSystem(new Guard<>(NPCComponent.getComponentType()) {});
        registry.registerSystem(new Guard<>(UUIDComponent.getComponentType()) {});
        registry.registerSystem(new Guard<>(EntityStatMap.getComponentType()) {});
        registry.registerSystem(new Guard<>(DeathComponent.getComponentType()) {});
        registry.registerSystem(new Guard<>(DeferredCorpseRemoval.getComponentType()) {});
        registry.registerSystem(new Guard<>(Frozen.getComponentType()) {});
        reservationField = field;
    }

    private abstract class Guard<T extends Component<EntityStore>> extends RefChangeSystem<EntityStore, T> {
        private final ComponentType<EntityStore, T> type;
        private Guard(ComponentType<EntityStore, T> type) { this.type = type; }
        @Override public ComponentType<EntityStore, T> componentType() { return type; }
        @Override public Query<EntityStore> getQuery() { return Query.any(); }
        @Override public void onComponentAdded(Ref<EntityStore> ref, T value, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
            invalidate(ref);
        }
        @Override public void onComponentSet(Ref<EntityStore> ref, T before, T after, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
            invalidate(ref);
        }
        @Override public void onComponentRemoved(Ref<EntityStore> ref, T value, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
            invalidate(ref);
        }
    }

    synchronized Reading read(NpcIdentity identity, World world, Store<EntityStore> store) {
        if (closed || !store.isInThread() || !NpcControlRuntime.PROVIDER.equals(identity.provider())
                || !identity.worldId().equals(world.getWorldConfig().getUuid())
                || world.getEntityStore().getStore() != store) return UNKNOWN;
        var ref = world.getEntityStore().getRefFromUUID(identity.entityId());
        if (ref == null) return UNAVAILABLE;
        try {
            if (!ref.isValid() || ref.getStore() != store) return discard(ref, UNAVAILABLE);
            var uuid = store.getComponent(ref, UUIDComponent.getComponentType());
            var npc = store.getComponent(ref, NPCComponent.getComponentType());
            var stats = store.getComponent(ref, EntityStatMap.getComponentType());
            if (uuid == null || !identity.entityId().equals(uuid.getUuid()) || npc == null || stats == null) return discard(ref, UNAVAILABLE);
            var hp = stats.get(DefaultEntityStatTypes.getHealth());
            var role = npc.getRole();
            if (hp == null || !Float.isFinite(hp.get()) || hp.get() <= 0 || role == null
                    || role.isRoleChangeRequested() || npc.isDespawning() || npc.isPlayingDespawnAnim()
                    || store.getComponent(ref, DeathComponent.getComponentType()) != null
                    || store.getComponent(ref, DeferredCorpseRemoval.getComponentType()) != null
                    || store.getComponent(ref, Frozen.getComponentType()) != null) return discard(ref, UNAVAILABLE);
            var field = reservationField;
            if (field == null || npc.getClass() != NPCComponent.class) return discard(ref, new Reading(Optional.empty(), Gate.PASS, Gate.UNKNOWN));
            if (npc.isReserved()) return discard(ref, new Reading(Optional.empty(), Gate.PASS, Gate.BLOCKED));

            var reservations = field.get(npc);
            var old = retained.get(ref);
            if (old != null && old.identity().equals(identity) && old.npc() == npc && old.uuid() == uuid
                    && old.stats() == stats && old.role() == role && old.reservation().current(reservations)) {
                return old.reading();
            }
            var fence = ReservationFence.capture(reservations);
            if (fence == null || !fence.current(reservations)) return discard(ref, UNKNOWN);
            var reading = clear(new StateVersion(epoch, revision = Math.incrementExact(revision)));
            if (old == null && retained.size() >= 4096) retained.pollFirstEntry();
            retained.put(ref, new Baseline(identity, npc, uuid, stats, role, fence, reading));
            return reading;
        } catch (RuntimeException | IllegalAccessException failure) {
            return discard(ref, UNKNOWN);
        }
    }

    private static Reading clear(StateVersion version) {
        return new Reading(Optional.of(version), Gate.PASS, Gate.PASS);
    }

    private Reading discard(Ref<EntityStore> ref, Reading reading) {
        retained.remove(ref);
        return reading;
    }

    private synchronized void invalidate(Ref<EntityStore> ref) { retained.remove(ref); }

    @Override public synchronized void close() {
        closed = true;
        retained.clear();
    }

    private static Field verifyReservationField() {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var pin : PINS.entrySet()) {
                var path = "/" + pin.getKey().getName().replace('.', '/') + ".class";
                try (var bytes = pin.getKey().getResourceAsStream(path)) {
                    if (bytes == null || !pin.getValue().equals(HexFormat.of().formatHex(digest.digest(bytes.readAllBytes())))) return null;
                }
            }
            var reservations = NPCComponent.class.getDeclaredField("reservedBy");
            return reservations.trySetAccessible() && ReservationFence.supported() ? reservations : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    /** An exhausted HashSet iterator still checks for structural changes in next() on the supported JDK. */
    static final class ReservationFence {
        private final HashSet<?> source;
        private final Iterator<?> generation;
        private ReservationFence(HashSet<?> source) {
            this.source = source;
            generation = source.iterator();
        }
        static ReservationFence capture(Object reservations) {
            if (reservations == null || reservations.getClass() != HashSet.class) return null;
            var set = (HashSet<?>) reservations;
            return set.isEmpty() ? new ReservationFence(set) : null;
        }
        boolean current(Object reservations) {
            if (source != reservations || !source.isEmpty()) return false;
            try {
                generation.next();
                return false;
            } catch (NoSuchElementException unchanged) {
                return true;
            } catch (ConcurrentModificationException changed) {
                return false;
            }
        }
        static boolean supported() {
            var set = new HashSet<UUID>();
            var id = UUID.randomUUID();
            var fence = capture(set);
            if (fence == null || !fence.current(set) || !fence.current(set)) return false;
            set.add(id);
            set.remove(id);
            return !fence.current(set);
        }
    }
}
