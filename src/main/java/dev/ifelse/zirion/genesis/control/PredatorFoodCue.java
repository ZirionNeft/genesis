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
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ActiveAnimationComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.npc.animations.NPCAnimationSlot;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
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
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Coordinates temporary canid attention and player-specific reactions around the native behaviour tick. */
final class PredatorFoodCue {
    private static final Field ATTITUDE_CACHE = qualifyCache();
    private static final long QUESTION_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long CLAIM_NANOS = Duration.ofMillis(500).toNanos();
    private static final long TIRED_REFRESH_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long WAKE_RETRY_NANOS = Duration.ofSeconds(2).toNanos();
    private static final AnimationSlot STATUS = NPCAnimationSlot.Status.getMappedSlot();
    private static final Set<String> SLEEP_STATUS = Set.of("Sleep", "Laydown", "Wake");
    private final NpcControlRuntime control;
    private final Supplier<StorageRuntime> storage;
    private final OfferFoodInteraction offerFood;
    private final ReleasedWolfContact contact;
    private final HytaleLogger logger;
    private final BushCamouflage camouflage;
    private final Map<Ref<EntityStore>, Cue> pending = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, List<Cue>> masks = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, FoodFocus> focuses = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Signal> signalled = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Long> questionShownAt = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Long> wakeAttempted = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Claim> claims = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, Tiredness> tiredness = new WeakHashMap<>();
    private final Map<Ref<EntityStore>, PredatorAttackGrace> attackGrace = new WeakHashMap<>();
    private final Map<NpcIdentity, Map<UUID, Instant>> truces = new ConcurrentHashMap<>();

    /** The animal's own player for this tick: a food holder it noticed, or a contact partner; hint says which prompt to show. */
    private record Hint(Ref<EntityStore> holder, boolean tired) {}
    private static final Hint NONE = new Hint(null, false);
    /** The nearest animal that currently claims a player's food offer. A closer claim wins, a stale claim expires. */
    private record Claim(Ref<EntityStore> npc, double distanceSquared, long at) {}
    private record FoodHolder(Ref<EntityStore> player, double distanceSquared) {}
    private record Tiredness(StorageRuntime backend, CompletableFuture<Optional<Instant>> deadline,
                             Optional<Instant> previous, long refreshAfter) {}
    private record FoodFocus(Ref<EntityStore> player, NativeWildFocus lease, StateTransitionController transition) {
        boolean transitioning() { return transition != null && transition.isRunningTransitionActions(); }
    }

    private record Cue(Ref<EntityStore> player, Int2ObjectMap<Attitude> cache, int index, Attitude previous,
                       boolean inContact) {
        void restore() {
            if (cache.get(index) != Attitude.FRIENDLY) return;
            if (previous == null) cache.remove(index);
            else cache.put(index, previous);
        }
    }

    private record Signal(Ref<EntityStore> player, FoodPressure pressure, boolean announced) {}

    private PredatorFoodCue(NpcControlRuntime control, Supplier<StorageRuntime> storage, OfferFoodInteraction offerFood,
                            ReleasedWolfContact contact, HytaleLogger logger, BushCamouflage camouflage) {
        this.control = control;
        this.storage = storage;
        this.offerFood = offerFood;
        this.contact = contact;
        this.logger = logger;
        this.camouflage = camouflage;
    }

    static PredatorFoodCue install(JavaPlugin plugin, NpcControlRuntime control, ReleasedWolfContact contact,
                                   Supplier<StorageRuntime> storage, OfferFoodInteraction offerFood, BushCamouflage camouflage) {
        if (ATTITUDE_CACHE == null) return null;
        var cue = new PredatorFoodCue(control, storage, offerFood, contact, plugin.getLogger(), camouflage);
        plugin.getEntityStoreRegistry().registerSystem(cue.new BeforeBehaviour());
        plugin.getEntityStoreRegistry().registerSystem(cue.new AfterBehaviour());
        plugin.getEntityStoreRegistry().registerSystem(cue.new Eating(contact));
        plugin.getEntityStoreRegistry().registerSystem(cue.new AttackStart());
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
            restoreMasks(target);
            var hint = cue(index, chunk, store);
            applyVisibility(index, chunk, target, store);
            if (offerFood.hasPrompt(target) || hint.holder() != null && withinPromptRange(store, target, hint.holder())) {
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

        private boolean withinPromptRange(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
            double range = control.contactRange();
            return player.isValid() && player.getStore() == store
                    && ReleasedWolfContact.distanceSquared(store, target, player) <= range * range;
        }

        /** The player this predator answers now, or NONE. Restores the previous tick's attitude override first. */
        private Hint cue(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store) {
            var target = chunk.getReferenceTo(index);
            var npc = chunk.getComponent(index, NPCEntity.getComponentType());
            var stale = pending.remove(target);
            if (stale != null) stale.restore();
            if (!acceptsMeat(npc.getRoleName()) || chunk.getComponent(index, DeathComponent.getComponentType()) != null) {
                forget(target);
                return NONE;
            }
            var state = store.getComponent(target, StateSupport.getComponentType());
            var behaviour = WildObservationPage.Cue.fromNativeState(state == null ? null : state.getStateName());
            boolean threatened = canRecoverThreat(npc.getRoleName(), behaviour);
            boolean resting = behaviour == WildObservationPage.Cue.RESTING;
            if (!threatened) clearExpiredGrace(target, System.nanoTime());
            if (behaviour != WildObservationPage.Cue.CALM && !threatened && !resting) {
                forget(target);
                return NONE;
            }
            var support = chunk.getComponent(index, WorldSupport.getComponentType());
            var contacted = NativeWildFocus.installed(npc) ? contact.wildPlayer(target) : null;
            if (contacted != null) {
                if (behaviour != WildObservationPage.Cue.CALM) return NONE;
                claim(target, contacted, -1);
                friendly(target, contacted, cache(support), true);
                return new Hint(contacted, false);
            }
            var marked = threatened ? store.getComponent(target, MarkedEntitySupport.getComponentType()) : null;
            var attackTarget = marked == null ? null : graceTarget(target, marked, store, false);
            if (threatened && attackTarget == null) {
                forget(target);
                return NONE;
            }
            var backend = storage.get();
            if (backend == null || backend.state() != StorageRuntime.State.READY || !control.hasFreshWildObservers(target)) {
                forget(target);
                return NONE;
            }
            double range = control.foodCueRange();
            if (range <= 0) {
                forget(target);
                return NONE;
            }
            double rangeSquared = range * range;
            var holder = threatened ? threatenedHolder(target, attackTarget, support, store, rangeSquared)
                    : nearestHolder(target, npc, support, store, rangeSquared);
            var uuid = holder == null ? null : chunk.getComponent(index, UUIDComponent.getComponentType());
            if (uuid != null) {
                var world = store.getExternalData().getWorld();
                var identity = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
                if (control.canShowFoodCue(identity, target, npc, world, store, threatened || resting)) {
                    var tired = tired(backend, identity, target);
                    var player = holder.player();
                    if (tired != null && (!threatened || control.heldFood(store, player, npc) != null)
                            && claim(target, player, holder.distanceSquared())) {
                        if (!tired) return foodCue(target, npc, holder, support, state, marked, resting, store);
                        forget(target);
                        return new Hint(player, true);
                    }
                }
            }

            forget(target);
            return NONE;
        }

        private Hint foodCue(Ref<EntityStore> target, NPCEntity npc, FoodHolder holder, WorldSupport support,
                             StateSupport state, MarkedEntitySupport marked, boolean resting, Store<EntityStore> store) {
            var player = holder.player();
            var cache = cache(support);
            if (cache == null) return NONE;
            var focus = focuses.get(target);
            if (focus != null && (!focus.lease().current() || focus.player() != player)) {
                releaseFocus(target);
                focus = null;
            }
            var signal = signal(target, player);
            if (signal.pressure().expired(Math.sqrt(holder.distanceSquared()), true, System.nanoTime())
                    && !truce(target, playerAt(player, store), store)) {
                forget(target);
                provoke(target, player, store);
                return NONE;
            }
            if (focus == null) {
                var lease = NativeWildFocus.offer(npc, player);
                if (lease == null) return NONE;
                focus = new FoodFocus(player, lease, state.getStateTransitionController());
                focuses.put(target, focus);
            }
            if (marked != null) {
                boolean wasAttacking = WildObservationPage.Cue.fromNativeState(state.getStateName()) == WildObservationPage.Cue.COMBAT;
                returnToIdle(target, npc, state, marked, store);
                var uuid = store.getComponent(target, UUIDComponent.getComponentType());
                var observer = store.getComponent(player, PlayerRef.getComponentType());
                if (uuid != null && observer != null)
                    logger.atInfo().log("Genesis attack grace redirected to food entity=%s player=%s combat=%s",
                            uuid.getUuid(), observer.getUuid(), wasAttacking);
            } else if (resting) {
                wake(target, state, store);
            } else {
                wakeAttempted.remove(target);
            }
            friendly(target, player, cache, false);
            return focus.transitioning() ? NONE : new Hint(player, false);
        }

        private void wake(Ref<EntityStore> target, StateSupport state, Store<EntityStore> store) {
            long now = System.nanoTime();
            var last = wakeAttempted.get(target);
            if (last != null && now - last < WAKE_RETRY_NANOS) return;
            wakeAttempted.put(target, now);
            state.setState(target, "Idle", "Default", store);
            var id = store.getComponent(target, UUIDComponent.getComponentType());
            logger.atInfo().log("Genesis food cue wake entity=%s state=%s",
                    id == null ? target : id.getUuid(), state.getStateName());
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
            restoreMasks(target);
            var cue = pending.remove(target);
            clearCamouflagedTarget(target, chunk.getComponent(index, NPCEntity.getComponentType()), store);
            if (cue == null) return;
            cue.restore();
            var focus = focuses.get(target);
            if (focus != null && !focus.transitioning() && idle(target, store)) clearSleepStatus(target, store);
            if (cue.inContact()) return;
            if (focus == null || !focus.lease().current() || !idle(target, store) || !cue.player().isValid()) {
                forget(target);
                return;
            }
            var from = store.getComponent(target, TransformComponent.getComponentType());
            if (from != null && !focus.transitioning() && firstSignal(target, cue.player(), System.nanoTime()))
                ParticleUtil.spawnParticleEffect("Question",
                        new Vector3d(from.getPosition()).add(0, eyeHeight(target, store) + 0.3, 0), store);
        }
    }

    private FoodHolder nearestHolder(Ref<EntityStore> target, NPCEntity npc, WorldSupport support,
                                     Store<EntityStore> store, double rangeSquared) {
        if (rangeSquared <= 0) return null;
        var focus = focuses.get(target);
        if (focus != null) {
            var ref = focus.player();
            var player = playerAt(ref, store);
            if (player != null && control.hasFreshWildObservation(target, player.getUuid()) && control.heldFood(store, ref, npc) != null) {
                var holder = eligibleHolder(target, ref, player, support, store, rangeSquared);
                if (holder != null) return holder;
            }
        }
        FoodHolder result = null;
        for (var player : store.getExternalData().getWorld().getPlayerRefs()) {
            var ref = player.getReference();
            if (ref == null || !ref.isValid() || ref.getStore() != store
                    || !control.hasFreshWildObservation(target, player.getUuid()) || control.heldFood(store, ref, npc) == null)
                continue;
            var holder = eligibleHolder(target, ref, player, support, store, rangeSquared);
            if (holder != null) {
                result = holder;
                rangeSquared = holder.distanceSquared();
            }
        }
        return result;
    }

    private FoodHolder threatenedHolder(Ref<EntityStore> target, Ref<EntityStore> ref, WorldSupport support,
                                        Store<EntityStore> store, double rangeSquared) {
        var player = playerAt(ref, store);
        return player != null && control.hasFreshWildObservation(target, player.getUuid())
                ? eligibleHolder(target, ref, player, support, store, rangeSquared) : null;
    }

    private static PlayerRef playerAt(Ref<EntityStore> ref, Store<EntityStore> store) {
        return ref != null && ref.isValid() && ref.getStore() == store ? store.getComponent(ref, PlayerRef.getComponentType()) : null;
    }

    private void applyVisibility(int index, ArchetypeChunk<EntityStore> chunk, Ref<EntityStore> target, Store<EntityStore> store) {
        boolean hasWearers = camouflage.hasWearers(store);
        if (truces.isEmpty() && !hasWearers) return;
        var npc = chunk.getComponent(index, NPCEntity.getComponentType());
        if (!camouflageRole(npc.getRoleName()) || chunk.getComponent(index, DeathComponent.getComponentType()) != null) return;
        var state = store.getComponent(target, StateSupport.getComponentType());
        if (state == null) return;
        var behaviour = WildObservationPage.Cue.fromNativeState(state.getStateName());
        var marked = store.getComponent(target, MarkedEntitySupport.getComponentType());
        var locked = marked == null ? null : marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
        var support = chunk.getComponent(index, WorldSupport.getComponentType());
        var attitudes = cache(support);
        if (attitudes == null) return;
        var identity = truces.isEmpty() ? null : identity(target, store);
        var peace = identity == null ? null : truces.get(identity);
        if (peace == null && !hasWearers) return;
        List<Cue> changed = null;
        for (var player : store.getExternalData().getWorld().getPlayerRefs()) {
            var ref = player.getReference();
            if (ref == null || !ref.isValid() || ref.getStore() != store) continue;
            boolean remembered = support.getOverriddenAttitude(ref) != null;
            boolean truce = !remembered && peace != null && inTruce(peace.get(player.getUuid()));
            boolean conceal = hasWearers && camouflage.conceals(store, target, ref, ref == locked || remembered);
            if (!truce && !conceal) continue;
            if (ref == locked && pursuing(behaviour)) returnToIdle(target, npc, state, marked, store);
            int playerIndex = ref.getIndex();
            if (attitudes.get(playerIndex) == Attitude.FRIENDLY) continue;
            var previous = attitudes.put(playerIndex, Attitude.FRIENDLY);
            if (changed == null) changed = new ArrayList<>();
            changed.add(new Cue(ref, attitudes, playerIndex, previous, false));
        }
        if (changed != null) masks.put(target, changed);
    }

    /** A flock signal or a direct target sensor can lock on without consulting the attitude cache. */
    private void clearCamouflagedTarget(Ref<EntityStore> target, NPCEntity npc, Store<EntityStore> store) {
        if (!camouflage.hasWearers(store) || !camouflageRole(npc.getRoleName())
                || store.getComponent(target, DeathComponent.getComponentType()) != null) return;
        var marked = store.getComponent(target, MarkedEntitySupport.getComponentType());
        var locked = marked == null ? null : marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
        if (!camouflage.conceals(store, target, locked, true)) return;
        var state = store.getComponent(target, StateSupport.getComponentType());
        if (state != null && pursuing(WildObservationPage.Cue.fromNativeState(state.getStateName())))
            returnToIdle(target, npc, state, marked, store);
    }

    private static boolean pursuing(WildObservationPage.Cue behaviour) {
        return behaviour == WildObservationPage.Cue.ALERT || behaviour == WildObservationPage.Cue.COMBAT
                || behaviour == WildObservationPage.Cue.SEARCHING;
    }

    private void restoreMasks(Ref<EntityStore> target) {
        if (masks.isEmpty()) return;
        var changed = masks.remove(target);
        if (changed != null) changed.forEach(Cue::restore);
    }

    private static void returnToIdle(Ref<EntityStore> target, NPCEntity npc, StateSupport state,
                                     MarkedEntitySupport marked, Store<EntityStore> store) {
        var interactions = store.getComponent(target, InteractionModule.get().getInteractionManagerComponent());
        if (interactions != null) {
            for (var chain : interactions.getChains().values()) {
                if (isPredatorStrike(npc.getRoleName(), chain.getInitialRootInteraction().getId())) interactions.cancelChains(chain);
            }
        }
        marked.setMarkedEntity(MarkedEntitySupport.DEFAULT_TARGET_SLOT, null);
        state.setState(target, "Idle", "Default", store);
    }

    void grantTruce(NpcIdentity npc, UUID actor, Instant until) {
        if (!inTruce(until)) return;
        truces.compute(npc, (ignored, existing) -> {
            var players = existing == null ? new ConcurrentHashMap<UUID, Instant>() : existing;
            players.merge(actor, until, (first, second) -> first.isAfter(second) ? first : second);
            return players;
        });
        long delay = Math.max(1, Duration.between(Instant.now(), until).toMillis() + 1);
        CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(() -> endTruce(npc, actor, until));
    }

    private void endTruce(NpcIdentity npc, UUID actor, Instant expected) {
        truces.computeIfPresent(npc, (ignored, players) -> {
            if (expected == null) players.remove(actor);
            else players.remove(actor, expected);
            return players.isEmpty() ? null : players;
        });
    }

    private static boolean inTruce(Instant until) {
        return until != null && Instant.now().isBefore(until);
    }

    private static NpcIdentity identity(Ref<EntityStore> npc, Store<EntityStore> store) {
        var uuid = store.getComponent(npc, UUIDComponent.getComponentType());
        return uuid == null ? null : new NpcIdentity(NpcControlRuntime.PROVIDER,
                store.getExternalData().getWorld().getWorldConfig().getUuid(), uuid.getUuid());
    }

    private boolean truce(Ref<EntityStore> npc, PlayerRef actor, Store<EntityStore> store) {
        if (actor == null || truces.isEmpty()) return false;
        var identity = identity(npc, store);
        var players = identity == null ? null : truces.get(identity);
        return players != null && inTruce(players.get(actor.getUuid()));
    }

    private FoodHolder eligibleHolder(Ref<EntityStore> target, Ref<EntityStore> ref, PlayerRef player, WorldSupport support,
                                      Store<EntityStore> store, double rangeSquared) {
        if (player == null || store.getComponent(ref, DeathComponent.getComponentType()) != null) return null;
        double distanceSquared = ReleasedWolfContact.distanceSquared(store, target, ref);
        return distanceSquared <= rangeSquared && support.getOverriddenAttitude(ref) == null
                && PermissionsModule.get().hasPermission(player.getUuid(), HytaleContactAuthorization.PERMISSION, false)
                && ReleasedWolfContact.visible(store, target, ref) ? new FoodHolder(ref, distanceSquared) : null;
    }

    private synchronized Ref<EntityStore> graceTarget(Ref<EntityStore> npc, MarkedEntitySupport marked,
                                                       Store<EntityStore> store, boolean forStrike) {
        var locked = marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
        if (forStrike && locked == null) return null;
        var grace = attackGrace.get(npc);
        if (locked == null && grace == null) return null;
        if (grace == null) {
            grace = new PredatorAttackGrace();
            attackGrace.put(npc, grace);
        }
        boolean player = locked != null && locked.isValid() && locked.getStore() == store
                && store.getComponent(locked, PlayerRef.getComponentType()) != null;
        return grace.player(locked, player, System.nanoTime());
    }

    private synchronized void clearExpiredGrace(Ref<EntityStore> npc, long now) {
        var grace = attackGrace.get(npc);
        if (grace != null && grace.expired(now)) attackGrace.remove(npc);
    }

    private synchronized void blockGrace(Ref<EntityStore> npc) {
        attackGrace.computeIfAbsent(npc, ignored -> new PredatorAttackGrace()).block(System.nanoTime());
    }

    private final class AttackStart extends EntityEventSystem<EntityStore, InteractionChainStartEvent> {
        AttackStart() { super(InteractionChainStartEvent.class); }

        @Override public Query<EntityStore> getQuery() {
            return Query.and(NPCEntity.getComponentType(), UUIDComponent.getComponentType(), WorldSupport.getComponentType());
        }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InteractionChainStartEvent event) {
            var npc = chunk.getComponent(index, NPCEntity.getComponentType());
            if (event.isCancelled() || !isPredatorStrike(npc.getRoleName(), event.getRootInteractionId())) return;
            var target = chunk.getReferenceTo(index);
            var state = store.getComponent(target, StateSupport.getComponentType());
            if (state == null || WildObservationPage.Cue.fromNativeState(state.getStateName()) != WildObservationPage.Cue.COMBAT)
                return;
            var marked = store.getComponent(target, MarkedEntitySupport.getComponentType());
            var locked = marked == null ? null : marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
            var support = chunk.getComponent(index, WorldSupport.getComponentType());
            if (camouflage.conceals(store, target, locked, true)
                    || truce(target, playerAt(locked, store), store) && support.getOverriddenAttitude(locked) == null) {
                event.setCancelled(true);
                return;
            }
            if (!acceptsMeat(npc.getRoleName())) return;
            // Direct combat can start its attack before the next behaviour tick. Never intercept a strike without its marked target.
            var player = marked == null ? null : graceTarget(target, marked, store, true);
            if (player == null || contact.wildPlayer(target) != null) return;

            var backend = storage.get();
            if (backend == null || backend.state() != StorageRuntime.State.READY
                    || !eligibleForGrace(target, player, support, store)) return;
            var world = store.getExternalData().getWorld();
            var uuid = chunk.getComponent(index, UUIDComponent.getComponentType());
            var identity = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
            if (control.canShowFoodCue(identity, target, npc, world, store, true)
                    && !Boolean.TRUE.equals(tired(backend, identity, target))) event.setCancelled(true);
        }
    }

    private boolean eligibleForGrace(Ref<EntityStore> target, Ref<EntityStore> player, WorldSupport support,
                                     Store<EntityStore> store) {
        double range = control.foodCueRange();
        return range > 0 && threatenedHolder(target, player, support, store, range * range) != null;
    }

    static boolean isNativeAttack(String role, String root) {
        return acceptsMeat(role) && isPredatorStrike(role, root);
    }

    static boolean isPredatorStrike(String role, String root) {
        return (wildWolf(role) && "Root_NPC_Wolf_Attack".equals(root))
                || ("Fox".equals(role) && "Root_NPC_Fox_Attack".equals(root));
    }

    static boolean camouflageRole(String role) {
        return wildWolf(role) || "Fox".equals(role);
    }

    private static boolean wildWolf(String role) {
        return "Wolf_Black".equals(role) || "Wolf_White".equals(role);
    }

    /** Whether this animal may be offered food by this player now: the nearest claimant wins, a stale claim expires. */
    private synchronized boolean claim(Ref<EntityStore> npc, Ref<EntityStore> player, double distanceSquared) {
        long now = System.nanoTime();
        var current = claims.get(player);
        if (current != null && !current.npc().equals(npc) && current.npc().isValid() && now - current.at() < CLAIM_NANOS
                && current.distanceSquared() <= distanceSquared) return false;
        claims.put(player, new Claim(npc, distanceSquared, now));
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
        return deadline == null ? null : deadline.isPresent() && Instant.now().isBefore(deadline.orElseThrow());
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
        return wildWolf(role) || "Fox".equals(role);
    }

    static boolean canRecoverThreat(String role, WildObservationPage.Cue behaviour) {
        return acceptsMeat(role) && (behaviour == WildObservationPage.Cue.ALERT || behaviour == WildObservationPage.Cue.COMBAT);
    }

    static boolean idle(Ref<EntityStore> target, Store<EntityStore> store) {
        var state = store.getComponent(target, StateSupport.getComponentType());
        return state != null && WildObservationPage.Cue.fromNativeState(state.getStateName()) == WildObservationPage.Cue.CALM;
    }

    static boolean sleepStatus(String animation) {
        return animation != null && SLEEP_STATUS.contains(animation);
    }

    /** The native Wake action clears the state but can leave its Sleep/Wake status pose on the model. */
    static void clearSleepStatus(Ref<EntityStore> target, Store<EntityStore> store) {
        if (!idle(target, store)) return;
        var entity = store.getComponent(target, NPCEntity.getComponentType());
        var active = store.getComponent(target, ActiveAnimationComponent.getComponentType());
        if (entity == null || active == null) return;
        var current = active.getActiveAnimations()[STATUS.ordinal()];
        if (sleepStatus(current)) entity.playAnimation(target, STATUS, null, store);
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

    private synchronized boolean firstSignal(Ref<EntityStore> npc, Ref<EntityStore> player, long now) {
        var signal = signal(npc, player);
        if (signal.announced()) return false;
        signalled.put(npc, new Signal(player, signal.pressure(), true));
        var lastQuestion = questionShownAt.get(npc);
        if (lastQuestion != null && now - lastQuestion < QUESTION_NANOS) return false;
        questionShownAt.put(npc, now);
        return true;
    }

    private void forget(Ref<EntityStore> npc) {
        synchronized (this) { signalled.remove(npc); }
        if (wakeAttempted.remove(npc) != null && npc.isValid()) clearSleepStatus(npc, npc.getStore());
        releaseFocus(npc);
    }

    private void releaseFocus(Ref<EntityStore> npc) {
        var focus = focuses.remove(npc);
        if (focus != null) focus.lease().reset();
    }

    boolean prepareContact(Ref<EntityStore> target) {
        var focus = focuses.get(target);
        if (focus != null && focus.transitioning()) return false;
        clear(target);
        return true;
    }

    void clear(Ref<EntityStore> npc) {
        restoreMasks(npc);
        var cue = pending.remove(npc);
        if (cue != null) cue.restore();
        forget(npc);
    }

    void hit(Ref<EntityStore> npc, Ref<EntityStore> actor, Store<EntityStore> store) {
        var entity = store.getComponent(npc, NPCEntity.getComponentType());
        if (entity == null || !acceptsMeat(entity.getRoleName())) return;
        var player = playerAt(actor, store);
        if (player != null && !truces.isEmpty()) {
            var identity = identity(npc, store);
            if (identity != null) endTruce(identity, player.getUuid(), null);
        }
        blockGrace(npc);
        boolean provoked = removeSignal(npc, actor);
        releaseFocus(npc);
        if (provoked) provoke(npc, actor, store);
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
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, BushCamouflage.ActionStart.class));
        }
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
                    if (npc.isValid() && control.eatingTamingFood(worldStore.getComponent(npc, NPCEntity.getComponentType()), item, root)
                            && removeSignal(npc, actor)) {
                        releaseFocus(npc);
                        provoke(npc, actor, worldStore);
                    }
                }
            });
        }
    }

    void provoke(Ref<EntityStore> npc, Ref<EntityStore> actor, Store<EntityStore> store) {
        if (!npc.isValid() || !actor.isValid() || actor.getStore() != store
                || store.getComponent(npc, DeathComponent.getComponentType()) != null) return;
        if (truce(npc, playerAt(actor, store), store)) return;
        var entity = store.getComponent(npc, NPCEntity.getComponentType());
        var state = store.getComponent(npc, StateSupport.getComponentType());
        if (entity == null || !acceptsMeat(entity.getRoleName()) || entity.getRole() == null || state == null)
            return;
        blockGrace(npc);
        var behaviour = WildObservationPage.Cue.fromNativeState(state.getStateName());
        if (behaviour != WildObservationPage.Cue.CALM && behaviour != WildObservationPage.Cue.ALERT) return;
        entity.getRole().setMarkedTarget(npc, store, "LockedTarget", actor);
        state.setState(npc, "Combat", "Message", store);
    }

    void close() {
        truces.clear();
        for (var npc : focuses.keySet()) {
            var store = npc.getStore();
            if (store.isInThread()) clear(npc);
            else if (store.getExternalData().getWorld().isAlive()) store.getExternalData().getWorld().execute(() -> clear(npc));
        }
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
