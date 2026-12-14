package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.dependency.SystemGroupDependency;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.RefChangeSystem;
import com.hypixel.hytale.component.system.HolderSystem;
import com.hypixel.hytale.component.system.tick.TickingSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.HytaleServer;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageEventSystem;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageModule;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageSystems;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.systems.NPCSystems;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.NpcControlState;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredPetName;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** SQLite desired state -> one live ECS representation. The worker never spawns, removes or swaps an NPC. */
final class NpcControlProjection extends RefSystem<EntityStore> implements AutoCloseable {
    private static final int PAGE = 32;
    private final ComponentType<EntityStore, GenesisNpcControl> type;
    private final Supplier<StorageRuntime> storage;
    private final NpcControlRuntime authority;
    private final HytaleLogger logger;
    private final NpcRoleTransition roles;
    private final PetMapMarkers petMarkers;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("genesis-control-outbox").factory());
    private final AtomicBoolean polling = new AtomicBoolean();
    private final Map<Ref<EntityStore>, Attachment> attachments = new ConcurrentHashMap<>();
    private final Map<PlayerPets, Set<Ref<EntityStore>>> petsByPlayer = new ConcurrentHashMap<>();
    private final Queue<Runnable> hydration = new ConcurrentLinkedQueue<>();
    private final Set<Ref<EntityStore>> confirmedDeaths = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private volatile boolean closed;
    private long cursor;

    private record PlayerPets(UUID owner, Store<EntityStore> world) {}

    /** Accessed only by the target world thread after insertion. */
    private static final class Attachment {
        UUID store;
        Version version;
        boolean released;
        StoredPetName petName;
        volatile StorageRuntime checkedUnclaimed;
        final NPCComponent npc;
        Attachment(NPCComponent npc) { this.npc = npc; }
    }

    NpcControlProjection(JavaPlugin plugin, Supplier<StorageRuntime> storage, NpcControlRuntime authority) {
        // This component has no codec. Acknowledged claims are hydrated again on RefAdded.
        type = plugin.getEntityStoreRegistry().registerComponent(GenesisNpcControl.class,
                () -> { throw new IllegalStateException("A durable claim is required"); });
        this.storage = storage;
        this.authority = authority;
        logger = plugin.getLogger();
        try {
            roles = new NpcRoleTransition(authority, logger, new NpcColumnJournal(plugin.getDataDirectory()));
        } catch (IOException | RuntimeException failure) {
            HytaleServer.get().shutdownServer();
            throw new IllegalStateException("Cannot replay Genesis native column redo safely", failure);
        }
        plugin.getEntityStoreRegistry().registerSystem(this);
        plugin.getEntityStoreRegistry().registerSystem(new CaptureHolder());
        plugin.getEntityStoreRegistry().registerSystem(new BeforeRoleChanges());
        plugin.getEntityStoreRegistry().registerSystem(new BeforeLethalDamage());
        plugin.getEntityStoreRegistry().registerSystem(new CandidateDeaths());
        petMarkers = new PetMapMarkers(type, this);
        plugin.getEntityStoreRegistry().registerSystem(petMarkers);
        plugin.getEntityStoreRegistry().registerSystem(new PetNameplates(type, this));
    }

    private final class CandidateDeaths extends RefChangeSystem<EntityStore, DeathComponent> {
        @Override public ComponentType<EntityStore, DeathComponent> componentType() { return DeathComponent.getComponentType(); }

        @Override public Query<EntityStore> getQuery() {
            return Query.and(NPCComponent.getComponentType(), UUIDComponent.getComponentType());
        }

        @Override public void onComponentAdded(Ref<EntityStore> ref, DeathComponent death,
                                               Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
            confirmDeath(ref, store);
        }

        @Override public void onComponentSet(Ref<EntityStore> ref, DeathComponent previous, DeathComponent death,
                                             Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
            if (death != null) confirmDeath(ref, store);
        }

        @Override public void onComponentRemoved(Ref<EntityStore> ref, DeathComponent death,
                                                 Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {}
    }

    private void confirmDeath(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (closed) return;
        var uuid = store.getComponent(ref, UUIDComponent.getComponentType());
        if (uuid == null || !confirmedDeaths.add(ref)) return;
        authority.forgetWildObservation(ref);
        authority.invalidatePetMovement(ref);
        var worldId = store.getExternalData().getWorld().getWorldConfig().getUuid();
        persistCandidateDeath(new NpcIdentity(NpcControlRuntime.PROVIDER, worldId, uuid.getUuid()));
    }

    /** The death read may precede the first observation's commit. Recheck after the observation completes. */
    boolean observationTargetDied(NpcIdentity npc, Ref<EntityStore> ref) {
        if (!confirmedDeaths.contains(ref)) return false;
        persistCandidateDeath(npc);
        return true;
    }

    private void persistCandidateDeath(NpcIdentity npc) {
        if (closed) return;
        var backend = storage.get();
        if (backend == null) {
            hydration.add(() -> persistCandidateDeath(npc));
            return;
        }
        backend.ready().thenCompose(ignored -> backend.use(repo -> repo.closeDeadWildCandidate(npc)))
                .exceptionally(failure -> {
                    logger.atWarning().withCause(failure).log("Genesis could not close dead wild candidate %s", npc.entityId());
                    return null;
                });
    }

    private final class BeforeLethalDamage extends DamageEventSystem {
        @Override public Query<EntityStore> getQuery() {
            return Query.and(NPCComponent.getComponentType(), EntityStatMap.getComponentType(), UUIDComponent.getComponentType());
        }

        @Override public Set<Dependency<EntityStore>> getDependencies() {
            var damage = DamageModule.get();
            return Set.of(new SystemGroupDependency<>(Order.AFTER, damage.getGatherDamageGroup()),
                    new SystemGroupDependency<>(Order.AFTER, damage.getFilterDamageGroup()),
                    new SystemDependency<>(Order.BEFORE, DamageSystems.ApplyDamage.class));
        }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, Damage damage) {
            if (closed) return;
            var world = store.getExternalData().getWorld();
            var uuid = chunk.getComponent(index, UUIDComponent.getComponentType()).getUuid();
            roles.deferLethal(new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid),
                    chunk.getReferenceTo(index), chunk.getComponent(index, EntityStatMap.getComponentType()), damage);
        }
    }

    private final class BeforeRoleChanges extends TickingSystem<EntityStore> {
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.BEFORE, RoleChangeSystem.class));
        }

        @Override public void tick(float seconds, int index, Store<EntityStore> store) {
            roles.beforeRoleChanges(store);
        }
    }

    private final class CaptureHolder extends HolderSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }
        @Override public void onEntityAdd(Holder<EntityStore> holder, AddReason reason, Store<EntityStore> store) {
            var uuid = holder.getComponent(UUIDComponent.getComponentType());
            if (closed || uuid == null) return;
            var world = store.getExternalData().getWorld();
            roles.holderAdded(new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid()),
                    holder, reason);
        }
        @Override public void onEntityRemoved(Holder<EntityStore> holder, RemoveReason reason, Store<EntityStore> store) {}
    }

    void start() {
        roles.qualifyOwnedRoles();
        worker.scheduleWithFixedDelay(this::poll, 0, 500, TimeUnit.MILLISECONDS);
    }

    boolean qualifies(ControlRoleBinding binding) {
        return roles.ownsQualifiedRole(binding.controlled());
    }

    @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }
    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, NPCSystems.AddedSystem.class));
    }

    @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
        if (closed) return;
        var npc = store.getComponent(ref, NPCComponent.getComponentType());
        var uuid = store.getComponent(ref, UUIDComponent.getComponentType());
        if (npc == null || uuid == null) return;
        var world = store.getExternalData().getWorld();
        var identity = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
        roles.refRegistered(identity, ref);
        // A later RefSystem can throw after Hytale has indexed the Ref. In that case
        // addEntity skips the command buffer, so this attachment stays unpublished.
        buffer.run(attachedStore -> finishAttachment(world, identity, ref, reason, npc, attachedStore));
    }

    private void finishAttachment(World world, NpcIdentity identity, Ref<EntityStore> ref, AddReason reason,
                                  NPCComponent npc, Store<EntityStore> store) {
        if (closed || !ref.isValid() || world.getEntityStore().getRefFromUUID(identity.entityId()) != ref
                || store.getComponent(ref, NPCComponent.getComponentType()) != npc) return;
        // A Holder may carry transient components after an in-memory detach/reattach.
        store.removeComponentIfExists(ref, type);
        var attachment = new Attachment(npc);
        attachments.put(ref, attachment);
        roles.added(identity, ref, reason, npc, store);
        if (store.getComponent(ref, DeathComponent.getComponentType()) != null) confirmDeath(ref, store);
        if (storage.get() == null) {
            hydration.add(() -> hydrate(world, identity, ref, attachment));
        } else {
            hydrate(world, identity, ref, attachment);
        }
    }

    private void hydrate(World world, NpcIdentity identity, Ref<EntityStore> ref, Attachment attachment) {
        var backend = storage.get();
        if (closed || backend == null || attachments.get(ref) != attachment) return;
        backend.ready().thenCompose(ignored -> backend.use(repo -> repo.loadNpcControlState(identity)))
                .thenCompose(state -> {
                    if (state.isEmpty()) {
                        world.execute(() -> {
                            if (attachments.get(ref) == attachment && attachment.version == null)
                                attachment.checkedUnclaimed = backend;
                        });
                        return CompletableFuture.completedFuture(true);
                    }
                    return dispatch(backend, world, identity, state, ref, attachment);
                })
                .whenComplete((applied, failure) -> {
                    if (!closed && attachments.get(ref) == attachment && (failure != null || !applied)) {
                        hydration.add(() -> hydrate(world, identity, ref, attachment));
                    }
                });
    }

    @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
        authority.forgetWildObservation(ref);
        authority.invalidatePetMovement(ref);
        if (store.getComponent(ref, DeathComponent.getComponentType()) != null) confirmDeath(ref, store);
        var owner = store.getComponent(ref, type);
        if (owner != null) unindexPet(ref, new PlayerPets(owner.owner(), store));
        if (attachments.remove(ref) != null) {
            var uuid = store.getComponent(ref, UUIDComponent.getComponentType());
            if (uuid != null) {
                var world = store.getExternalData().getWorld();
                var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
                authority.invalidateFocus(npc, ref, "NPC removed");
                roles.removed(npc, ref, reason, store);
            }
        }
    }

    private void poll() {
        if (closed || !polling.compareAndSet(false, true)) return;
        var backend = storage.get();
        if (backend == null || backend.state() != StorageRuntime.State.READY) {
            polling.set(false);
            return;
        }
        for (int i = 0; i < PAGE; i++) {
            var task = hydration.poll();
            if (task == null) break;
            task.run();
        }
        backend.use(repo -> repo.pendingControl(cursor, PAGE).thenCompose(page -> {
            if (page.isEmpty()) cursor = 0;
            var chain = CompletableFuture.completedFuture(false);
            for (var pending : page) {
                chain = chain.thenCompose(ignored -> {
                    cursor = pending.sequence();
                    if (closed) return CompletableFuture.completedFuture(false);
                    final TamingRepository.ControlDelivery delivery;
                    try {
                        delivery = TamingRepository.controlDelivery(pending);
                    } catch (IllegalArgumentException unsupported) {
                        return CompletableFuture.completedFuture(false);
                    }
                    return repo.loadNpcControlState(delivery.npc()).thenCompose(state -> state.isEmpty()
                            ? CompletableFuture.completedFuture(false)
                            : dispatch(backend, delivery.npc(), state, null, null)
                                .thenCompose(applied -> applied && !closed ? repo.confirmRoleInstalled(state.orElseThrow())
                                        .thenCompose(confirmed -> confirmed && !closed ? repo.acknowledgeControl(delivery)
                                                : CompletableFuture.completedFuture(false))
                                        : CompletableFuture.completedFuture(false))).exceptionally(failure -> false);
                });
            }
            return chain;
        })).whenComplete((ignored, failure) -> polling.set(false));
    }

    private CompletableFuture<Boolean> dispatch(StorageRuntime backend, NpcIdentity npc, Optional<NpcControlState> state,
                                                  Ref<EntityStore> expectedRef, Attachment expectedAttachment) {
        var universe = Universe.get();
        var world = universe == null ? null : universe.getWorld(npc.worldId());
        return dispatch(backend, world, npc, state, expectedRef, expectedAttachment);
    }

    private CompletableFuture<Boolean> dispatch(StorageRuntime backend, World world, NpcIdentity npc, Optional<NpcControlState> state,
                                                  Ref<EntityStore> expectedRef, Attachment expectedAttachment) {
        if (closed || world == null || !npc.provider().equals(NpcControlRuntime.PROVIDER))
            return CompletableFuture.completedFuture(false);

        var done = new CompletableFuture<Boolean>();
        world.execute(() -> {
            if (done.isDone() || closed || backend != storage.get() || backend.state() != StorageRuntime.State.READY) {
                done.complete(false);
                return;
            }
            try {
                done.complete(apply(world, npc, state, expectedRef, expectedAttachment));
            } catch (RuntimeException failure) {
                logger.atWarning().atMostEvery(1, TimeUnit.MINUTES).log("Genesis control projection deferred: %s", failure.getClass().getSimpleName());
                done.complete(false);
            }
        });
        return done.completeOnTimeout(false, 3, TimeUnit.SECONDS);
    }

    private boolean apply(World world, NpcIdentity npc, Optional<NpcControlState> state,
                          Ref<EntityStore> expectedRef, Attachment expectedAttachment) {
        if (!npc.worldId().equals(world.getWorldConfig().getUuid())) return false;
        var store = world.getEntityStore().getStore();
        var ref = world.getEntityStore().getRefFromUUID(npc.entityId());
        if (!store.isInThread()) return false;
        if (ref == null) {
            if (expectedRef == null && state.filter(value -> value.npc().equals(npc)).isPresent()) roles.recover(npc, store);
            return false;
        }
        if (!ref.isValid() || ref.getStore() != store) return false;
        var attachment = attachments.get(ref);
        if (attachment == null || (expectedRef != null && (ref != expectedRef || attachment != expectedAttachment))) return false;
        var uuid = store.getComponent(ref, UUIDComponent.getComponentType());
        if (uuid == null || !npc.entityId().equals(uuid.getUuid())
                || store.getComponent(ref, NPCComponent.getComponentType()) != attachment.npc) return false;

        if (state.isEmpty()) {
            // A missing-row read that started before a commit must not undo a newer applied revision.
            if (attachment.version == null) projectOwner(ref, store, null);
            return false;
        }
        var desired = state.orElseThrow();
        if (!desired.npc().equals(npc)) return false;
        attachment.checkedUnclaimed = null;
        if (attachment.version != null && attachment.store.equals(desired.storeId())
                && attachment.version.revision() > desired.version().revision()) return false;

        if (desired.claim().isPresent()) authority.invalidateFocus(npc, ref, "control claimed");
        var claim = desired.claim().filter(value -> value.controller().equals(WildAdoptionPolicy.GENESIS_CONTROLLER));
        if (claim.isEmpty()) {
            authority.invalidatePetMovement(ref);
            // A previously confirmed Genesis role may need replay after loading an older native save.
            if (desired.roleInstalled() && !roles.reconcile(npc, desired.roleBinding().orElseThrow(),
                    ref, attachment.npc, store)) return false;
            projectOwner(ref, store, null);
        } else {
            var owner = claim.orElseThrow().owner();
            var deployableType = DeployableComponent.getComponentType();
            if (owner.isEmpty() || attachment.npc.isReserved() || deployableType == null || store.getComponent(ref, deployableType) != null
                    || !NpcControlRuntime.nativeLinksClear(ref, store)
                    || authority.projectionConflicts(npc)) {
                projectOwner(ref, store, null);
                return false;
            }
            if (desired.roleBinding().isPresent() && !roles.reconcile(npc, desired.roleBinding().orElseThrow(),
                    ref, attachment.npc, store)) return false;
            projectOwner(ref, store, new GenesisNpcControl(npc, owner.orElseThrow(), desired.storeId(), desired.version()));
        }
        attachment.store = desired.storeId();
        attachment.version = desired.version();
        attachment.released = desired.claim().isEmpty() && desired.roleInstalled();
        return true;
    }

    private void projectOwner(Ref<EntityStore> ref, Store<EntityStore> store, GenesisNpcControl owner) {
        var previous = store.getComponent(ref, type);
        if (Objects.equals(previous, owner)) return;
        authority.invalidatePetMovement(ref);
        if (owner == null) {
            store.removeComponentIfExists(ref, type);
            attachments.get(ref).petName = null;
        } else {
            store.putComponent(ref, type, owner);
            petsByPlayer.computeIfAbsent(new PlayerPets(owner.owner(), store), ignored -> new HashSet<>()).add(ref);
            var backend = storage.get();
            if (backend != null) {
                backend.use(repo -> repo.loadPetName(owner.npc())).thenAcceptAsync(
                        name -> name.ifPresent(value -> updatePetName(ref, store, owner, value)), store.getExternalData().getWorld());
            }
        }
        if (previous != null && (owner == null || !previous.owner().equals(owner.owner()))) {
            unindexPet(ref, new PlayerPets(previous.owner(), store));
        }
    }

    String petName(Ref<EntityStore> target) {
        var attachment = attachments.get(target);
        return attachment == null || attachment.petName == null ? "" : attachment.petName.name();
    }

    void updatePetName(Ref<EntityStore> target, Store<EntityStore> store, GenesisNpcControl owner, StoredPetName name) {
        if (closed || !owner.equals(projectedOwner(target, store))) return;
        var attachment = attachments.get(target);
        var previous = attachment.petName;
        if (previous == null || previous.version().revision() < name.version().revision()) attachment.petName = name;
    }

    private void unindexPet(Ref<EntityStore> ref, PlayerPets player) {
        petsByPlayer.computeIfPresent(player, (ignored, pets) -> {
            pets.remove(ref);
            return pets.isEmpty() ? null : pets;
        });
    }

    /** World thread. Until there is explicit selection, only an unambiguous active pet can receive orders. */
    NpcControlRuntime.ActivePet activePet(UUID player, Store<EntityStore> store) {
        var pets = petsByPlayer.get(new PlayerPets(player, store));
        if (pets == null) return null;
        NpcControlRuntime.ActivePet selected = null;
        for (var ref : pets) {
            var pet = livingPet(player, ref, store);
            if (pet == null) continue;
            if (selected != null) return null;
            selected = pet;
        }
        return selected;
    }

    NpcControlRuntime.ActivePet nearestPet(UUID player, Ref<EntityStore> viewer, Store<EntityStore> store, double range) {
        var pets = petsByPlayer.get(new PlayerPets(player, store));
        if (pets == null) return null;
        double closest = range * range;
        NpcControlRuntime.ActivePet selected = null;
        for (var ref : pets) {
            var pet = livingPet(player, ref, store);
            if (pet == null) continue;
            double distance = ReleasedWolfContact.distanceSquared(store, ref, viewer);
            if (distance <= closest && (selected == null || distance < closest
                    || pet.owner().npc().entityId().compareTo(selected.owner().npc().entityId()) < 0)) {
                selected = pet;
                closest = distance;
            }
        }
        return selected;
    }

    NpcControlRuntime.ActivePet livingPet(UUID player, Ref<EntityStore> ref, Store<EntityStore> store) {
        var owner = projectedOwner(ref, store);
        return owner != null && owner.owner().equals(player) && store.getComponent(ref, DeathComponent.getComponentType()) == null
                ? new NpcControlRuntime.ActivePet(ref, owner) : null;
    }

    boolean hasAppliedRelease(NpcIdentity npc, Ref<EntityStore> target, NpcControlState release, Store<EntityStore> store) {
        if (target == null || !target.isValid() || target.getStore() != store
                || !npc.equals(release.npc()) || !release.roleInstalled() || release.claim().isPresent()) return false;
        var attachment = attachments.get(target);
        return attachment != null && attachment.released && release.storeId().equals(attachment.store)
                && attachment.version.activationEpoch() == release.version().activationEpoch()
                && attachment.version.revision() <= release.version().revision()
                && store.getComponent(target, type) == null;
    }

    boolean hasAppliedOwner(Ref<EntityStore> target, NpcControlState state, UUID owner, Store<EntityStore> store) {
        return new GenesisNpcControl(state.npc(), owner, state.storeId(), state.version()).equals(projectedOwner(target, store));
    }

    GenesisNpcControl projectedOwner(Ref<EntityStore> target, Store<EntityStore> store) {
        return target != null && target.isValid() && target.getStore() == store && attachments.containsKey(target)
                ? store.getComponent(target, type) : null;
    }

    boolean confirmedUnclaimed(Ref<EntityStore> target, StorageRuntime backend) {
        var attachment = attachments.get(target);
        return backend != null && attachment != null && attachment.checkedUnclaimed == backend
                && backend.state() == StorageRuntime.State.READY;
    }

    @Override public void close() {
        closed = true;
        petMarkers.close();
        worker.shutdownNow();
        roles.clear();
        hydration.clear();
        confirmedDeaths.clear();
        attachments.clear();
        petsByPlayer.clear();
    }
}
