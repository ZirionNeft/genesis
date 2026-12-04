package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.physics.util.PhysicsMath;
import com.hypixel.hytale.server.core.modules.interaction.event.InteractionChainStartEvent;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.ParticleUtil;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.role.support.WorldSupport;
import com.hypixel.hytale.server.npc.systems.RoleSystems;
import com.hypixel.hytale.server.npc.systems.SteeringSystem;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.joml.Vector3d;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Briefly removes a food holder from the predator's ordinary threat detection. */
final class PredatorFoodCue {
    private static final Field ATTITUDE_CACHE = qualifyCache();
    private static final long OBSERVATION_RETRY_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long CLAIM_NANOS = Duration.ofMillis(500).toNanos();
    private static final long TIRED_REFRESH_NANOS = Duration.ofSeconds(3).toNanos();
    private final NpcControlRuntime control;
    private final Supplier<StorageRuntime> storage;
    private final OfferFoodInteraction offerFood;
    private final ReleasedWolfContact contact;
    private final Map<Ref<EntityStore>, Cue> pending = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Signal> signalled = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Map<Ref<EntityStore>, Observation>> observations = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Claim> claims = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Tiredness> tiredness = new WeakHashMap<>();

    /** The animal's own player for this tick: a food holder it noticed, or a contact partner; hint says which prompt to show. */
    private record Hint(Ref<EntityStore> holder, boolean tired) {}
    private static final Hint NONE = new Hint(null, false);
    /** The nearest animal that currently claims a player's food offer. A closer claim wins, a stale claim expires. */
    private record Claim(Ref<EntityStore> npc, double distance, long at) {}
    private record Tiredness(StorageRuntime backend, CompletableFuture<Optional<Instant>> deadline,
                             Optional<Instant> previous, long refreshAfter) {}

    private record Cue(Ref<EntityStore> player, Int2ObjectMap<Attitude> cache, int index, Attitude previous,
                       boolean inContact) {
        void restore() {
            if (cache.get(index) != Attitude.FRIENDLY) return;
            if (previous == null) cache.remove(index);
            else cache.put(index, previous);
        }
    }

    private record Signal(Ref<EntityStore> player, FoodPressure pressure, boolean announced) {}
    private record Observation(StorageRuntime backend, CompletableFuture<Boolean> saved, long retryAfter) {}

    private PredatorFoodCue(NpcControlRuntime control, Supplier<StorageRuntime> storage, OfferFoodInteraction offerFood,
                            ReleasedWolfContact contact) {
        this.control = control;
        this.storage = storage;
        this.offerFood = offerFood;
        this.contact = contact;
    }

    static PredatorFoodCue install(JavaPlugin plugin, NpcControlRuntime control, ReleasedWolfContact contact,
                                   Supplier<StorageRuntime> storage, OfferFoodInteraction offerFood) {
        if (ATTITUDE_CACHE == null) return null;
        var cue = new PredatorFoodCue(control, storage, offerFood, contact);
        plugin.getEntityStoreRegistry().registerSystem(cue.new BeforeBehaviour());
        plugin.getEntityStoreRegistry().registerSystem(cue.new AfterBehaviour());
        plugin.getEntityStoreRegistry().registerSystem(cue.new Eating(contact));
        return cue;
    }

    private final class BeforeBehaviour extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return Query.and(NPCEntity.getComponentType(), WorldSupport.getComponentType()); }
        @Override public boolean isParallel(int archetypeIndex, int size) { return false; }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, RoleSystems.PreBehaviourSupportTickSystem.class),
                    new SystemDependency<>(Order.BEFORE, RoleSystems.BehaviourTickSystem.class));
        }
        @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var target = chunk.getReferenceTo(index);
            var hint = cue(index, chunk, store);
            if (hint.holder() != null || offerFood.hasPrompt(target)) {
                buffer.run(worldStore -> {
                    var holder = hint.holder();
                    if (holder == null || !target.isValid() || !holdsClaim(target, holder)
                            || (!hint.tired() && !idle(target, worldStore))) {
                        offerFood.withdraw(target, worldStore);
                    } else {
                        offerFood.sync(target, holder, hint.tired(), worldStore);
                    }
                });
            }
        }

        /** The player this predator answers now, or NONE. Restores the previous tick's attitude override first. */
        private Hint cue(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store) {
            var target = chunk.getReferenceTo(index);
            var npc = chunk.getComponent(index, NPCEntity.getComponentType());
            var stale = pending.remove(target);
            if (stale != null) stale.restore();
            var state = store.getComponent(target, StateSupport.getComponentType());
            var behaviour = WildObservationPage.Cue.fromNativeState(state == null ? null : state.getStateName());
            boolean alertedFox = canCalmAlert(npc.getRoleName(), behaviour);
            if (!acceptsMeat(npc.getRoleName()) || (behaviour != WildObservationPage.Cue.CALM && !alertedFox)) {
                forget(target);
                return NONE;
            }
            var support = chunk.getComponent(index, WorldSupport.getComponentType());
            var contacted = behaviour == WildObservationPage.Cue.CALM ? contact.wildPlayer(target) : null;
            if (contacted != null) {
                // The contact partner is the only player this animal answers; it must not flee from them while the contact lasts.
                claim(target, contacted, -1);
                friendly(target, contacted, cache(support), true);
                return new Hint(contacted, false);
            }
            var marked = alertedFox ? store.getComponent(target, MarkedEntitySupport.getComponentType()) : null;
            var alertTarget = marked == null ? null : marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
            if (alertedFox && alertTarget == null) {
                forget(target);
                return NONE;
            }
            var uuid = chunk.getComponent(index, UUIDComponent.getComponentType());
            if (uuid == null) {
                forget(target);
                return NONE;
            }
            var world = store.getExternalData().getWorld();
            var identity = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
            var player = nearestHolder(identity, target, npc, support, store, alertTarget);
            if (player != null && control.canShowFoodCue(identity, target, npc, world, store, alertedFox)) {
                var backend = storage.get();
                var tired = backend == null ? null : tired(backend, identity, target);
                if (tired != null && claim(target, player, ReleasedWolfContact.distance(store, target, player))) {
                    if (!tired) return foodCue(target, player, support, state, marked, alertedFox, store);
                    forget(target);
                    return new Hint(player, true);
                }
            }
            forget(target);
            return NONE;
        }

        private Hint foodCue(Ref<EntityStore> target, Ref<EntityStore> player, WorldSupport support, StateSupport state,
                             MarkedEntitySupport marked, boolean alertedFox, Store<EntityStore> store) {
            var cache = cache(support);
            if (cache == null) return new Hint(player, false);
            var signal = signal(target, player);
            if (signal.pressure().expired(ReleasedWolfContact.distance(store, target, player), true, System.nanoTime())) {
                forget(target);
                if (alertedFox) state.setState(target, "Combat", "Message", store);
                else provoke(target, player, store);
                return NONE;
            }
            if (alertedFox) {
                state.setState(target, "Idle", "Default", store);
                marked.setMarkedEntity(MarkedEntitySupport.DEFAULT_TARGET_SLOT, null);
            }
            friendly(target, player, cache, false);
            return new Hint(player, false);
        }

        private void friendly(Ref<EntityStore> target, Ref<EntityStore> player, Int2ObjectMap<Attitude> cache,
                              boolean inContact) {
            if (cache == null || !player.isValid()) return;
            int playerIndex = player.getIndex();
            var previous = cache.put(playerIndex, Attitude.FRIENDLY);
            pending.put(target, new Cue(player, cache, playerIndex, previous, inContact));
        }
    }

    private final class AfterBehaviour extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return NPCEntity.getComponentType(); }
        @Override public boolean isParallel(int archetypeIndex, int size) { return false; }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, RoleSystems.BehaviourTickSystem.class),
                    new SystemDependency<>(Order.BEFORE, SteeringSystem.class));
        }
        @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var target = chunk.getReferenceTo(index);
            var cue = pending.remove(target);
            if (cue == null) return;
            cue.restore();
            if (cue.inContact()) return;
            var role = chunk.getComponent(index, NPCEntity.getComponentType()).getRole();
            if (role == null || !idle(target, store) || !cue.player().isValid()) {
                forget(target);
                return;
            }
            var from = store.getComponent(target, TransformComponent.getComponentType());
            var to = store.getComponent(cue.player(), TransformComponent.getComponentType());
            if (from == null || to == null) return;
            var origin = new Vector3d(from.getPosition()).add(0, eyeHeight(target, store), 0);
            var direction = new Vector3d(to.getPosition()).add(0, eyeHeight(cue.player(), store), 0).sub(origin);
            if (direction.isFinite() && direction.lengthSquared() > 1e-8) {
                float yaw = PhysicsMath.normalizeTurnAngle(PhysicsMath.headingFromDirection(direction.x(), direction.z()));
                role.getHeadSteering().setYaw(yaw).setPitch(PhysicsMath.pitchFromDirection(direction.x(), direction.y(), direction.z()))
                        .setRelativeTurnSpeed(1);
                role.getBodySteering().setYaw(yaw).setRelativeTurnSpeed(1);
                // Curiosity, not affection: hearts are reserved for taming turns the animal liked.
                if (firstSignal(target, cue.player()))
                    ParticleUtil.spawnParticleEffect("Question", origin.add(0, 0.3, 0), store);
            }
        }
    }

    private Ref<EntityStore> nearestHolder(NpcIdentity identity, Ref<EntityStore> target, NPCEntity npc,
                                           WorldSupport support, Store<EntityStore> store, Ref<EntityStore> alertTarget) {
        double nearest = control.foodCueRange();
        var backend = storage.get();
        if (nearest <= 0 || backend == null || backend.state() != StorageRuntime.State.READY) return null;
        Ref<EntityStore> result = null;
        for (var player : store.getExternalData().getWorld().getPlayerRefs()) {
            var ref = player.getReference();
            if (ref == null || !ref.isValid() || ref.getStore() != store
                    || (alertTarget != null && !alertTarget.equals(ref))
                    || store.getComponent(ref, DeathComponent.getComponentType()) != null || control.heldFood(store, ref, npc) == null)
                continue;
            double distance = ReleasedWolfContact.distance(store, target, ref);
            if (distance <= nearest && support.getOverriddenAttitude(ref) == null
                    && PermissionsModule.get().hasPermission(player.getUuid(), HytaleContactAuthorization.PERMISSION, false)
                    && ReleasedWolfContact.visible(store, target, ref)
                    && observed(backend, identity, target, player, ref)) {
                result = ref;
                nearest = distance;
            }
        }
        return result;
    }

    private synchronized boolean observed(StorageRuntime backend, NpcIdentity identity, Ref<EntityStore> target,
                                          PlayerRef player, Ref<EntityStore> ref) {
        var viewers = observations.computeIfAbsent(target, ignored -> new WeakHashMap<>());
        var previous = viewers.get(ref);
        long now = System.nanoTime();
        if (previous != null && previous.backend() == backend) {
            if (previous.saved().getNow(false)) return true;
            if (!previous.saved().isDone() || now - previous.retryAfter() < 0) return false;
        }
        var actor = player.getUuid();
        var saved = backend.use(repo -> repo.observedWildCandidate(identity, actor).thenApply(Optional::isPresent))
                .completeOnTimeout(false, OBSERVATION_RETRY_NANOS, TimeUnit.NANOSECONDS)
                .exceptionally(failure -> false);
        viewers.put(ref, new Observation(backend, saved, now + OBSERVATION_RETRY_NANOS));
        return saved.getNow(false);
    }

    synchronized void rememberObservation(StorageRuntime backend, Ref<EntityStore> target, Ref<EntityStore> actor) {
        observations.computeIfAbsent(target, ignored -> new WeakHashMap<>())
                .put(actor, new Observation(backend, CompletableFuture.completedFuture(true), 0));
    }

    /** Whether this animal may be offered food by this player now: the nearest claimant wins, a stale claim expires. */
    private synchronized boolean claim(Ref<EntityStore> npc, Ref<EntityStore> player, double distance) {
        long now = System.nanoTime();
        var current = claims.get(player);
        if (current != null && !current.npc().equals(npc) && current.npc().isValid() && now - current.at() < CLAIM_NANOS
                && current.distance() <= distance) return false;
        claims.put(player, new Claim(npc, distance, now));
        return true;
    }

    private synchronized boolean holdsClaim(Ref<EntityStore> npc, Ref<EntityStore> player) {
        var current = claims.get(player);
        return current != null && current.npc() == npc;
    }

    /** Returns null until a cooldown has been read or if storage is unavailable. */
    private synchronized Boolean tired(StorageRuntime backend, NpcIdentity identity, Ref<EntityStore> target) {
        long now = System.nanoTime();
        var entry = tiredness.get(target);
        if (entry == null || entry.backend() != backend) {
            entry = loadCooldown(backend, identity, null, now);
            tiredness.put(target, entry);
        }
        var deadline = entry.deadline().getNow(entry.previous());
        if (entry.deadline().isDone() && now - entry.refreshAfter() >= 0) {
            entry = loadCooldown(backend, identity, deadline, now);
            tiredness.put(target, entry);
            deadline = entry.deadline().getNow(entry.previous());
        }
        return deadline == null ? null : deadline.filter(Instant.now()::isBefore).isPresent();
    }

    private static Tiredness loadCooldown(StorageRuntime backend, NpcIdentity identity, Optional<Instant> previous, long now) {
        var loaded = backend.use(repo -> repo.wildRetryAt(identity))
                .completeOnTimeout(null, TIRED_REFRESH_NANOS, TimeUnit.NANOSECONDS)
                .exceptionally(failure -> null);
        return new Tiredness(backend, loaded, previous, now + TIRED_REFRESH_NANOS);
    }

    synchronized void invalidateCooldown(Ref<EntityStore> target) {
        tiredness.remove(target);
    }

    static boolean acceptsMeat(String role) {
        return "Wolf_Black".equals(role) || "Fox".equals(role);
    }

    static boolean canCalmAlert(String role, WildObservationPage.Cue behaviour) {
        return "Fox".equals(role) && behaviour == WildObservationPage.Cue.ALERT;
    }

    static boolean idle(Ref<EntityStore> target, Store<EntityStore> store) {
        var state = store.getComponent(target, StateSupport.getComponentType());
        return state != null && WildObservationPage.Cue.fromNativeState(state.getStateName()) == WildObservationPage.Cue.CALM;
    }

    private static float eyeHeight(Ref<EntityStore> ref, Store<EntityStore> store) {
        var model = store.getComponent(ref, ModelComponent.getComponentType());
        return model == null || model.getModel() == null ? 0 : model.getModel().getEyeHeight();
    }

    private synchronized Signal signal(Ref<EntityStore> npc, Ref<EntityStore> player) {
        var existing = signalled.get(npc);
        if (existing != null && existing.player() == player) return existing;
        var signal = new Signal(player, new FoodPressure(), false);
        signalled.put(npc, signal);
        return signal;
    }

    private synchronized boolean firstSignal(Ref<EntityStore> npc, Ref<EntityStore> player) {
        var signal = signal(npc, player);
        if (signal.announced()) return false;
        signalled.put(npc, new Signal(player, signal.pressure(), true));
        return true;
    }

    private synchronized void forget(Ref<EntityStore> npc) {
        signalled.remove(npc);
    }

    void clear(Ref<EntityStore> npc) {
        var cue = pending.remove(npc);
        if (cue != null) cue.restore();
        forget(npc);
    }

    void hit(Ref<EntityStore> npc, Ref<EntityStore> actor, Store<EntityStore> store) {
        if (removeSignal(npc, actor)) provoke(npc, actor, store);
    }

    private synchronized boolean removeSignal(Ref<EntityStore> npc, Ref<EntityStore> actor) {
        var signal = signalled.get(npc);
        return signal != null && signal.player() == actor && signalled.remove(npc, signal);
    }

    private synchronized java.util.List<Ref<EntityStore>> interestedIn(Ref<EntityStore> actor) {
        return signalled.entrySet().stream().filter(entry -> entry.getValue().player() == actor)
                .map(Map.Entry::getKey).toList();
    }

    private final class Eating extends EntityEventSystem<EntityStore, InteractionChainStartEvent> {
        private final ReleasedWolfContact contact;
        Eating(ReleasedWolfContact contact) {
            super(InteractionChainStartEvent.class);
            this.contact = contact;
        }
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InteractionChainStartEvent event) {
            var stack = event.getContext().getHeldItem();
            if (event.isCancelled() || stack == null || stack.isEmpty()) return;
            var actor = chunk.getReferenceTo(index);
            var item = stack.getItemId();
            var root = event.getRootInteractionId();
            buffer.run(worldStore -> {
                if (event.isCancelled() || !actor.isValid()) return;
                contact.eating(actor, item, root, worldStore);
                for (var npc : interestedIn(actor)) {
                    if (npc.isValid() && control.eatingTamingFood(worldStore.getComponent(npc, NPCEntity.getComponentType()), item, root))
                        hit(npc, actor, worldStore);
                }
            });
        }
    }

    static void provoke(Ref<EntityStore> npc, Ref<EntityStore> actor, Store<EntityStore> store) {
        if (!npc.isValid() || !actor.isValid() || actor.getStore() != store
                || store.getComponent(npc, DeathComponent.getComponentType()) != null) return;
        var entity = store.getComponent(npc, NPCEntity.getComponentType());
        var state = store.getComponent(npc, StateSupport.getComponentType());
        if (entity == null || !acceptsMeat(entity.getRoleName()) || entity.getRole() == null || state == null || !idle(npc, store))
            return;
        entity.getRole().setMarkedTarget(npc, store, "LockedTarget", actor);
        state.setState(npc, "Combat", "Message", store);
    }

    @SuppressWarnings("unchecked")
    private static Int2ObjectMap<Attitude> cache(WorldSupport support) {
        try {
            return ATTITUDE_CACHE.get(support) instanceof Int2ObjectOpenHashMap<?> map
                    ? (Int2ObjectMap<Attitude>) map : null;
        } catch (IllegalAccessException unavailable) {
            return null;
        }
    }

    private static Field qualifyCache() {
        if (NativeRoleQueue.supported() == null) return null;
        try (var bytes = WorldSupport.class.getResourceAsStream("WorldSupport.class")) {
            if (bytes == null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes()))
                    .equals("93225a015cd07bb7285bd95c4e1bfa7e7b06eca9c812d5c7ee51cc4bcd46b86e")) return null;
            var field = WorldSupport.class.getDeclaredField("attitudeCache");
            return field.trySetAccessible() && Int2ObjectMap.class.equals(field.getType()) ? field : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }
}
