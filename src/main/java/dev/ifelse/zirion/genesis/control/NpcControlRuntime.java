package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.builtin.mounts.MountPlugin;
import com.hypixel.hytale.builtin.mounts.MountedByComponent;
import com.hypixel.hytale.builtin.mounts.NPCMountComponent;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.core.universe.world.storage.provider.IndexedStorageChunkStorageProvider.IndexedStorageChunkSaver;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.spawning.SpawningPlugin;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.control.RestorationPolicy;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import dev.ifelse.zirion.genesis.persistence.taming.GentlePlayRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.NpcControlState;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.ControlReceipt;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Plugin-owned collector. No player payload, Role ID, marker or absent component can publish authority facts. */
public final class NpcControlRuntime implements AutoCloseable {
    public static final ContentId PROVIDER = ContentId.parse("genesis:hytale_entity_store");
    private static final ContentId CREATION = ContentId.parse("genesis:creation_ledger");
    private static final ContentId GENESIS = ContentId.parse("genesis:control_ledger");
    private static final ContentId EXTERNAL = ContentId.parse("genesis:external_control_review");
    private static final ContentId NATIVE = ContentId.parse("genesis:native_control_review");
    private static final ContentId DEPLOYABLE = ContentId.parse("hytale:deployable_controller");
    private static final ContentId MOUNT = ContentId.parse("hytale:mount_controller");
    private static final NpcAuthority.Controller MOUNTED = controller(MOUNT);
    private static final NpcAuthority.Controller SPAWNER = controller(ContentId.parse("hytale:spawn_controller"));
    private static final NpcAuthority.Controller NO_NATIVE_LINK =
            new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty());
    private static final Field MOUNT_PASSENGERS = mountPassengersField();
    private static final AtomicReference<NpcControlRuntime> ACTIVE = new AtomicReference<>();
    private final NpcAuthority authority = new NpcAuthority(Map.of(CREATION, Set.of(NpcAuthority.Domain.PROVENANCE),
            GENESIS, Set.of(NpcAuthority.Domain.OWNERSHIP, NpcAuthority.Domain.CONTROL),
            EXTERNAL, Set.of(NpcAuthority.Domain.OWNERSHIP, NpcAuthority.Domain.CONTROL),
            NATIVE, Set.of(NpcAuthority.Domain.OWNERSHIP, NpcAuthority.Domain.CONTROL)));
    private final NpcAuthority.Publisher creation = authority.enroll(CREATION), genesis = authority.enroll(GENESIS), external = authority.enroll(EXTERNAL), nativeControl = authority.enroll(NATIVE);
    private final NativePermissionVersions permissions = new NativePermissionVersions();
    private final NativeSubjectVersions subjects = new NativeSubjectVersions();
    private final ExternalNpcControl externalSources;
    private final Set<NpcIdentity> createdFixtures = new HashSet<>();
    private final Set<NpcIdentity> nativeWild = new HashSet<>();
    private final UUID configurationEpoch = UUID.randomUUID();
    private final Supplier<ConfigurationRuntime.Snapshot> configuration;
    private final ContactAdmission admission;
    private final WildObservationAdmissions observations = new WildObservationAdmissions(System::nanoTime);
    private volatile boolean closed;
    private NpcControlProjection projection;
    private ReleasedWolfContact releasedContact;
    private PredatorFoodCue predatorFoodCue;
    private BushCamouflage bushCamouflage;
    private NativeFoodPersistence nativeFood;
    private OwnedScanCommand ownedScan;
    private PetMovementCommand petMovement;
    private PetActions petActions;
    private PetPresentation petPresentation;
    private WildObservationCommand wildObservation;
    private com.hypixel.hytale.server.core.task.TaskRegistry tasks;
    private volatile Map<String, NativeOwnedRole> ownedBindings = Map.of();
    private TamingEmotes tamingEmotes;
    private final PetAnimations petAnimations = new PetAnimations(this);
    private OfferFoodInteraction offerFood;
    private VanillaControlScope vanillaScope;
    private volatile NativeWildFocus.Bindings wildBindings;
    private final TamingFoodRegistry tamingFoods = new TamingFoodRegistry();
    private Supplier<StorageRuntime> storage = () -> null;

    private NpcControlRuntime(Supplier<ConfigurationRuntime.Snapshot> configuration,ExternalNpcControl externalSources) {
        this.configuration = Objects.requireNonNull(configuration);
        this.externalSources=Objects.requireNonNull(externalSources);
        authority.freeze();
        var checks = new BeforeContactChecks(ForkJoinPool.commonPool()); checks.freeze();
        admission = new ContactAdmission(authority, checks);
    }
    public static NpcControlRuntime install(Supplier<ConfigurationRuntime.Snapshot> configuration) {
        return install(configuration,new ExternalNpcControl(Set.of(ExternalNpcControl.UNCONFIGURED)));
    }
    /** Explicit trusted startup integrations only; default missing coverage remains unknown. */
    public static NpcControlRuntime install(Supplier<ConfigurationRuntime.Snapshot> configuration,ExternalNpcControl externalSources) {
        return installRuntime(configuration, externalSources, true);
    }

    public static NpcControlRuntime installForPlugin(Supplier<ConfigurationRuntime.Snapshot> configuration) {
        return installRuntime(configuration, new ExternalNpcControl(Set.of(ExternalNpcControl.UNCONFIGURED)), false);
    }

    private static synchronized NpcControlRuntime installRuntime(Supplier<ConfigurationRuntime.Snapshot> configuration,
                                                                 ExternalNpcControl externalSources, boolean freezeSources) {
        if (ACTIVE.get() != null) throw new IllegalStateException("Control runtime already installed");
        var runtime = new NpcControlRuntime(configuration, externalSources);
        if (freezeSources) externalSources.freeze();
        ACTIVE.set(runtime);
        return runtime;
    }

    public ExternalNpcControl.Registration registerExternalControl(ExternalNpcControl.Source source) {
        return externalSources.register(ExternalNpcControl.UNCONFIGURED, source);
    }
    public static Optional<NpcAuthority.Snapshot> inspect(NpcIdentity npc) {
        var current = ACTIVE.get(); return current == null ? Optional.empty() : Optional.of(current.authority.read(npc));
    }
    synchronized boolean open() { return !closed; }
    synchronized void nativeWild(NpcIdentity npc) {
        if (closed || createdFixtures.contains(npc)) throw new IllegalStateException("Closed or diagnostic origin");
        creation.publish(npc,authority.read(npc).version(),new NpcAuthority.Observation(Optional.of(Origin.VANILLA_WILD),Optional.empty(),Optional.empty()));
        nativeWild.add(npc);
    }
    synchronized void withdrawNativeWild(NpcIdentity npc) {
        if (!closed && nativeWild.remove(npc)) creation.withdraw(npc,authority.read(npc).version());
    }
    private synchronized boolean diagnostic(NpcIdentity npc) { return createdFixtures.contains(npc); }
    public void installNativeTracking(com.hypixel.hytale.server.core.plugin.JavaPlugin plugin,
                                      Supplier<StorageRuntime> storage) {
        this.storage = storage;
        tasks = plugin.getTaskRegistry();
        vanillaScope = new VanillaControlScope(plugin);
        subjects.install(plugin);
        projection = new NpcControlProjection(plugin, storage, this);
        petPresentation = new PetPresentation(tasks);
        releasedContact = new ReleasedWolfContact(plugin.getLogger(), this);
        var gameplay = new RetamingGameplay(this, releasedContact, storage, plugin.getLogger());
        wildObservation = new WildObservationCommand(this, gameplay, storage, configuration);
        plugin.getCommandRegistry().registerCommand(wildObservation);
        plugin.getEntityStoreRegistry().registerSystem(new WildObservationGlow(wildObservation));
        plugin.getEntityStoreRegistry().registerSystem(new AnimalCardPage.InventoryChanged());
        bushCamouflage = new BushCamouflage(plugin);
        petAnimations.install(plugin);
        ownedScan = new OwnedScanCommand(this, projection, storage, configuration);
        plugin.getCommandRegistry().registerCommand(ownedScan);
        petMovement = new PetMovementCommand(this, storage);
        petMovement.install(plugin);
        plugin.getCommandRegistry().registerCommand(petMovement);
        petActions = new PetActions(this, petMovement, ownedScan);
        petActions.install(plugin);
        tamingEmotes = new TamingEmotes(wildObservation, gameplay, petAnimations, ownedScan);
        AnimalActions.install(plugin, this, wildObservation, tamingEmotes, petActions);
        offerFood = OfferFoodInteraction.install(plugin, this, gameplay, tamingEmotes::feedback);
        predatorFoodCue = PredatorFoodCue.install(plugin, this, releasedContact, storage, offerFood, bushCamouflage);
        nativeFood = new NativeFoodPersistence(plugin);
        plugin.getEntityStoreRegistry().registerSystem(new RetamingDamageSystem(releasedContact, predatorFoodCue));
        plugin.getCommandRegistry().registerCommand(new RetamingGameCommand(gameplay));
        plugin.getCommandRegistry().registerCommand(new RetamingGameCommand(gameplay, true));
        NativeWildOrigins.install(plugin,this,storage);
        if (Boolean.getBoolean("genesis.compatibilityProbe")) {
            plugin.getCommandRegistry().registerCommand(new ContactCheckCommand(this, plugin.getLogger()));
            plugin.getCommandRegistry().registerCommand(new RetamingContactCommand(this, plugin.getLogger()));
        }
    }

    void scheduleOnWorld(World world, Runnable task, long delay, TimeUnit unit) {
        if (closed) throw new RejectedExecutionException("Genesis NPC runtime closed");
        tasks.schedule(task, delay, unit, world);
    }

    PetAnimations petAnimations() { return petAnimations; }

    void dismissPetWheel(Ref<EntityStore> player) {
        if (petActions != null) petActions.cancel(player);
    }

    void showAdoption(PlayerRef actor, NpcIdentity npc, Store<EntityStore> store) {
        if (petPresentation == null) return;
        var target = store.getExternalData().getRefFromUUID(npc.entityId());
        petPresentation.adopted(actor, target, store);
    }

    GenesisNpcControl projectedPet(Ref<EntityStore> target, Store<EntityStore> store) {
        return closed || projection == null ? null : projection.projectedOwner(target, store);
    }

    record ActivePet(Ref<EntityStore> target, GenesisNpcControl owner) {}

    ActivePet activePet(PlayerRef actor, Store<EntityStore> store) {
        return livePetActor(actor, store) ? projection.activePet(actor.getUuid(), store) : null;
    }

    ActivePet selectNearbyPet(PlayerRef actor, Store<EntityStore> store, float range) {
        if (!livePetActor(actor, store)) return null;
        var viewer = actor.getReference();
        var aimed = TargetUtil.getTargetEntity(viewer, range, store);
        var pet = projection.livingPet(actor.getUuid(), aimed, store);
        return pet != null ? pet : projection.nearestPet(actor.getUuid(), viewer, store, range);
    }

    boolean stillOwnsPet(PlayerRef actor, Store<EntityStore> store, ActivePet pet) {
        return livePetActor(actor, store) && pet.equals(projection.livingPet(actor.getUuid(), pet.target(), store));
    }

    String petName(Ref<EntityStore> pet) {
        return projection.petName(pet);
    }

    private boolean livePetActor(PlayerRef actor, Store<EntityStore> store) {
        var player = actor.getReference();
        return !closed && projection != null && player != null && player.isValid() && player.getStore() == store
                && store.getComponent(player, PlayerRef.getComponentType()) == actor
                && store.getComponent(player, DeathComponent.getComponentType()) == null;
    }

    record PetCare(StorageRuntime backend, GentlePlayRepository.Start start) {}

    CompletableFuture<Optional<PetCare>> preparePetCare(GenesisNpcControl owner, Ref<EntityStore> target, Store<EntityStore> store) {
        var backend = storage.get();
        var config = configuration.get();
        if (backend == null || config == null) return CompletableFuture.completedFuture(Optional.empty());
        var rules = config.catalogs().gameplayRules().gentlePlay();
        return verifyPetOwner(owner, target, store).thenCompose(allowed -> {
            if (!allowed || backend != storage.get()) return CompletableFuture.completedFuture(Optional.empty());
            return backend.useGentlePlay(repo -> repo.prepare(owner.npc(), owner.owner(), owner.version(), rules))
                    .thenApply(start -> Optional.of(new PetCare(backend, start)));
        });
    }

    boolean isCurrentPet(GenesisNpcControl owner, Ref<EntityStore> target, Store<EntityStore> store, StorageRuntime backend) {
        var deployable = DeployableComponent.getComponentType();
        if (storage.get() != backend || backend.state() != StorageRuntime.State.READY
                || !owner.equals(projectedPet(target, store)) || deployable == null
                || store.getComponent(target, deployable) != null || !nativeLinksClear(target, store)) return false;
        var npc = store.getComponent(target, NPCComponent.getComponentType());
        var binding = npc == null ? null : NpcTamingCatalog.bundled().forControlled(npc.getRoleName());
        return binding != null && npc.getRole() != null && projection.qualifies(binding)
                && roleCoverage(owner.npc()).isPresent();
    }

    void invalidatePetMovement(Ref<EntityStore> target) {
        if (petMovement != null) petMovement.invalidate(target);
    }

    CompletableFuture<Boolean> verifyPetOwner(GenesisNpcControl expected, Ref<EntityStore> target, Store<EntityStore> store) {
        var backend = storage.get();
        var npc = expected.npc();
        var world = store.getExternalData().getWorld();
        return readControl(backend, npc, Duration.ofSeconds(2)).thenApplyAsync(reading -> {
            var state = reading.state().orElse(null);
            var deployable = DeployableComponent.getComponentType();
            return backend != null && backend == storage.get() && backend.state() == StorageRuntime.State.READY
                    && state != null && expected.equals(projectedPet(target, store))
                    && world.getEntityStore().getRefFromUUID(npc.entityId()) == target
                    && matchesPetOwner(expected, state, store.getComponent(target, NPCComponent.getComponentType()))
                    && deployable != null && store.getComponent(target, deployable) == null
                    && nativeLinksClear(target, store) && roleCoverage(npc).isPresent();
        }, world);
    }

    private boolean matchesPetOwner(GenesisNpcControl expected, NpcControlState state, NPCComponent npc) {
        return npc != null && npc.getRole() != null && state.roleInstalled() && state.npc().equals(expected.npc())
                && state.storeId().equals(expected.store()) && state.version().equals(expected.version())
                && state.roleBinding().filter(binding -> binding.controlled().equals(npc.getRoleName())
                        && projection.qualifies(binding)).isPresent()
                && state.claim().filter(claim -> claim.owner().filter(expected.owner()::equals).isPresent()
                        && claim.controller().equals(WildAdoptionPolicy.GENESIS_CONTROLLER)).isPresent();
    }

    public void startProjection() {
        tamingFoods.freeze();
        if (vanillaScope != null && externalSources.needsSource(ExternalNpcControl.UNCONFIGURED)) {
            vanillaScope.start();
            vanillaScope.reportAtBoot();
            externalSources.register(ExternalNpcControl.UNCONFIGURED, vanillaScope);
        }
        externalSources.freeze();
        ownedBindings = NativeOwnedRole.qualifyReleased();
        wildBindings = NativeWildFocus.Bindings.qualify();
        projection.start();
    }

    boolean projectionConflicts(NpcIdentity npc) {
        if (closed) return true;
        var review = externalSources.collect(npc);
        return review.ownership().state() == OwnerState.OWNED || review.ownership().state() == OwnerState.CONFLICT
                || review.controller().state() == ClaimState.CLAIMED
                || review.failures().contains(ExternalNpcControl.Failure.CONTROLLER_CONFLICT)
                || review.sources().values().stream().anyMatch(source -> source.npc().equals(npc)
                    && (source.ownership().ownerId().isPresent() || source.controller().state() == ClaimState.CLAIMED));
    }

    Optional<StateVersion> roleCoverage(NpcIdentity npc) {
        return closed ? Optional.empty() : unclaimedCoverage(externalSources.collect(npc));
    }

    private static Optional<StateVersion> unclaimedCoverage(ExternalNpcControl.Review review) {
        if (!review.failures().isEmpty() || review.ownership().state() != OwnerState.UNOWNED
                || review.controller().state() != ClaimState.UNCLAIMED) return Optional.empty();
        return review.version();
    }

    /** This capability is retained only by plugin setup and the isolated new-fixture creator. */
    public DiagnosticAuthorityObserver diagnosticObserver() {
        return new DiagnosticAuthorityObserver() {
            @Override public void created(NpcIdentity npc) {
                synchronized (NpcControlRuntime.this) {
                    if (closed || !createdFixtures.add(npc)) throw new IllegalStateException("Duplicate or closed creation source");
                    creation.publish(npc, authority.read(npc).version(), new NpcAuthority.Observation(Optional.of(Origin.ADMIN_FIXTURE), Optional.empty(), Optional.empty()));
                    recordControl(npc, false);
                }
            }
            @Override public void contactRoleApplied(NpcIdentity npc, boolean inContact) {
                synchronized (NpcControlRuntime.this) {
                    if (closed || !createdFixtures.contains(npc)) throw new IllegalStateException("Unknown diagnostic creation");
                    recordControl(npc, inContact);
                }
            }
        };
    }
    private void recordControl(NpcIdentity npc, boolean inContact) {
        var controller = ContentId.parse(inContact ? "genesis:diagnostic_contact_controller" : "genesis:diagnostic_fixture_controller");
        genesis.publish(npc, authority.read(npc).version(), new NpcAuthority.Observation(Optional.empty(),
                Optional.of(new Ownership(OwnerState.UNOWNED, Optional.empty())),
                Optional.of(new NpcAuthority.Controller(ClaimState.CLAIMED, Optional.of(controller)))));
    }
    public CompletableFuture<ContactAdmission.Result> prepare(Request request, PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        return prepare(request, actor, world, store, storage.get(), budget, false);
    }

    private CompletableFuture<ContactAdmission.Result> prepare(Request request, PlayerRef actor, World world, Store<EntityStore> store,
                                                                StorageRuntime backend, Duration budget, boolean wildGame) {
        if (!store.isInThread()) throw new IllegalStateException("World thread required");
        return readControl(backend, request.npc(), budget).thenComposeAsync(reading ->
                admission.prepare(request, () -> collect(request, actor, world, store, backend,
                        reading.state(), reading.confirmedAbsent(), wildGame), world, budget).thenCompose(result -> {
                    if (!(result instanceof ContactAdmission.Passed passed)) return CompletableFuture.completedFuture(result);
                    return readControl(backend, request.npc(), budget).thenApplyAsync(fresh ->
                            admission.confirm(passed, collect(request, actor, world, store, backend,
                                    fresh.state(), fresh.confirmedAbsent(), wildGame)), world);
                }), world);
    }

    private record ControlReading(Optional<NpcControlState> state, boolean confirmedAbsent) {
        private static final ControlReading UNKNOWN = new ControlReading(Optional.empty(), false);
        private static final ControlReading ABSENT = new ControlReading(Optional.empty(), true);
    }

    private static CompletableFuture<ControlReading> readControl(StorageRuntime backend, NpcIdentity npc, Duration budget) {
        if (backend == null) return CompletableFuture.completedFuture(ControlReading.UNKNOWN);
        return backend.use(repo -> loadControl(repo, npc))
                .completeOnTimeout(ControlReading.UNKNOWN, budget.toNanos(), TimeUnit.NANOSECONDS)
                .exceptionally(unavailable -> ControlReading.UNKNOWN);
    }

    private static CompletableFuture<ControlReading> loadControl(TamingRepository repo, NpcIdentity npc) {
        return repo.loadNpcControlState(npc).thenCompose(found -> {
            if (found.isEmpty()) return CompletableFuture.completedFuture(ControlReading.ABSENT);
            var stored = new ControlReading(found, false);
            var state = found.orElseThrow();
            if (!state.roleInstalled() || state.claim().isPresent()) return CompletableFuture.completedFuture(stored);
            return repo.findCandidate(npc).thenApply(candidate ->
                    candidate.filter(value -> value.snapshot().extensions().isEmpty()).isPresent()
                            ? stored : ControlReading.UNKNOWN);
        });
    }

    double contactRange() {
        var config = configuration.get();
        return config == null ? 0 : config.catalogs().gameplayRules().taming().contactRange().doubleValue();
    }

    double foodCueRange() {
        var config = configuration.get();
        return config == null || !config.config().taming().enabled() ? 0
                : config.catalogs().gameplayRules().observation().rangeBlocks();
    }

    void rememberWildObservation(StorageRuntime backend, Ref<EntityStore> target, UUID actor) {
        if (!closed && backend == storage.get()) observations.remember(target, actor);
    }

    boolean hasFreshWildObservation(Ref<EntityStore> target, UUID actor) {
        return !closed && observations.allows(target, actor);
    }

    boolean hasFreshWildObservers(Ref<EntityStore> target) {
        return !closed && observations.hasObservers(target);
    }

    boolean canOfferWildFood(Ref<EntityStore> target, PlayerRef actor) {
        var player = actor.getReference();
        return !closed && player != null && (releasedContact.wildPlayer(target) == player
                || observations.allows(target, actor.getUuid()));
    }

    boolean observationTargetDied(NpcIdentity npc, Ref<EntityStore> target) {
        return projection.observationTargetDied(npc, target);
    }

    void forgetWildObservation(Ref<EntityStore> target) {
        observations.forget(target);
    }

    boolean canShowFoodCue(NpcIdentity npc, Ref<EntityStore> ref, NPCComponent entity, World world, Store<EntityStore> store,
                           boolean recoveringThreat) {
        if (!qualifiedWildRole(npc, ref, entity, store) || NativeWildFocus.installed(entity)) return false;
        var subject = subjects.read(npc, world, store);
        return subject.available() == Gate.PASS && subject.unreserved() == Gate.PASS
                && canUseWildFocus(ref, entity, store, world, recoveringThreat);
    }

    boolean qualifiedWildRole(NpcIdentity npc, Ref<EntityStore> ref, NPCComponent entity, Store<EntityStore> store) {
        var deployable = DeployableComponent.getComponentType();
        return !closed && deployable != null
                && store.getComponent(ref, deployable) == null && nativeLinksClear(ref, store)
                && qualifiedWildBinding(npc, ref, entity, store, storage.get()) != null && roleCoverage(npc).isPresent();
    }

    private RegistryFingerprint qualifiedWildBinding(NpcIdentity npc, Ref<EntityStore> ref, NPCComponent entity,
                                                      Store<EntityStore> store, StorageRuntime backend) {
        var bindings = wildBindings;
        if (bindings == null || diagnostic(npc) || !projection.confirmedUnclaimed(ref, backend)) return null;
        return bindings.check(ref, entity, store);
    }

    NativeFoodPersistence nativeFood() { return nativeFood; }

    OfferFoodInteraction offerFood() { return offerFood; }

    void provokeWildPredator(Ref<EntityStore> target, Ref<EntityStore> actor, Store<EntityStore> store) {
        if (predatorFoodCue != null) predatorFoodCue.provoke(target, actor, store);
    }

    boolean prepareFoodContact(Ref<EntityStore> target) {
        return predatorFoodCue == null || predatorFoodCue.prepareContact(target);
    }

    void grantTamingTruce(NpcIdentity npc, PlayerRef actor, Instant until) {
        if (predatorFoodCue != null) predatorFoodCue.grantTruce(npc, actor.getUuid(), until);
    }

    void invalidateFoodCooldown(Ref<EntityStore> target) {
        if (predatorFoodCue != null) predatorFoodCue.invalidateCooldown(target);
    }

    public void registerTamingFood(TamingFoodRegistry.Food food) { tamingFoods.register(food); }

    WolfFood heldFood(Store<EntityStore> store, Ref<EntityStore> player, NPCComponent entity) {
        if (entity == null) return null;
        var held = WolfFood.selected(store, player);
        return held != null && foodForRole(entity.getRoleName(), held.stack().getItemId()) != null ? held : null;
    }

    int foodSuitability(Store<EntityStore> store, Ref<EntityStore> player, NPCComponent entity) {
        if (entity == null) return 0;
        var held = WolfFood.selected(store, player);
        var food = held == null ? null : foodForRole(entity.getRoleName(), held.stack().getItemId());
        return food == null ? 0 : food.suitability();
    }

    private TamingFoodRegistry.Food foodForRole(String role, String itemId) {
        var catalog = NpcTamingCatalog.bundled();
        var binding = catalog.forSource(role);
        if (binding == null) binding = catalog.forControlled(role);
        return binding == null ? null : tamingFoods.get(binding.observation().founder(), itemId);
    }

    boolean eatingTamingFood(NPCComponent entity, String itemId, String root) {
        if (entity == null || root == null) return false;
        var binding = NpcTamingCatalog.bundled().forSource(entity.getRoleName());
        var food = binding == null ? null : tamingFoods.get(binding.observation().founder(), itemId);
        return food != null && food.eatingRoots().contains(root);
    }

    TamingRepository.RetamingRules rulesFor(GameAdmission permit) {
        var config = admittedConfiguration(permit);
        var previous = permit.state().session();
        return new TamingRepository.RetamingRules(config.revision(), config.config().taming(),
                previous.snapshot().sessionId(), previous.version());
    }

    record GameState(NpcControlState control, TamingRepository.StoredSession session, boolean currentAttempt,
                     TamingRepository.StoredCandidate candidate) {
        GameState(NpcControlState control, TamingRepository.StoredSession session, boolean currentAttempt) {
            this(control, session, currentAttempt, null);
        }
        boolean wild() { return candidate != null; }
    }

    private static CompletableFuture<Optional<GameState>> gameState(StorageRuntime backend, NpcIdentity npc) {
        return backend.use(repo -> repo.loadNpcControlState(npc).thenCompose(found -> {
            var released = found.filter(NpcControlRuntime::releasedWithRole);
            if (released.isEmpty()) return CompletableFuture.completedFuture(Optional.<GameState>empty());
            var release = released.orElseThrow();
            return repo.findCandidate(npc).thenCompose(candidate -> {
                if (candidate.isEmpty() || !candidate.orElseThrow().snapshot().extensions().isEmpty())
                    return CompletableFuture.completedFuture(Optional.<GameState>empty());
                return repo.currentSession(candidate.orElseThrow().snapshot().candidate().candidateId()).thenCompose(previous -> {
                    if (previous.isEmpty() || !previous.orElseThrow().snapshot().extensions().isEmpty())
                        return CompletableFuture.completedFuture(Optional.<GameState>empty());
                    var session = previous.orElseThrow();
                    return repo.isRetamingAttempt(session.snapshot().sessionId(), npc, release.version())
                            .thenApply(current -> Optional.of(new GameState(release, session, current)));
                });
            });
        }));
    }

    record GameAdmission(GameState state, ContactAdmission.Frame frame, ControlRoleBinding binding) {}

    CompletableFuture<GameAdmission> prepareWildGame(Request request, PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        return prepare(request, actor, world, store, backend, budget, true).thenCompose(result -> {
            if (!(result instanceof ContactAdmission.Passed passed) || passed.frame().conditions().releasedGenesis())
                return CompletableFuture.failedFuture(new IllegalStateException("ADMISSION_DENIED " + result));
            return backend.use(repo -> repo.observedWildAttempt(request.npc(), actor.getUuid()))
                    .orTimeout(budget.toNanos(), TimeUnit.NANOSECONDS).thenApplyAsync(found -> {
                        var observed = found.orElseThrow(() -> new IllegalStateException("OBSERVE_FIRST"));
                        var target = world.getEntityStore().getRefFromUUID(request.npc().entityId());
                        var npc = target == null || !target.isValid() ? null : store.getComponent(target, NPCComponent.getComponentType());
                        var candidate = observed.candidate().snapshot().candidate();
                        var binding = npc == null ? null : NpcTamingCatalog.bundled().forSource(npc.getRoleName());
                        if (binding == null || !binding.observation().founder().equals(candidate.founder()))
                            throw new IllegalStateException("STATE_CHANGED");
                        var state = new GameState(null, observed.session().orElse(null), observed.session().isPresent(), observed.candidate());
                        var permit = new GameAdmission(state, passed.frame(), binding);
                        if (!gameCurrent(request, actor, world, store, backend, permit))
                            throw new IllegalStateException("STATE_CHANGED");
                        return permit;
                    }, world);
        });
    }

    ConfigurationRuntime.Snapshot admittedConfiguration(GameAdmission permit) {
        var config = configuration.get();
        if (config == null || !permit.frame().configurationVersion().equals(Optional.of(new StateVersion(configurationEpoch, config.revision()))))
            throw new IllegalStateException("Taming configuration changed");
        return config;
    }

    CompletableFuture<GameAdmission> prepareGame(Request request, PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        return gameState(backend, request.npc()).orTimeout(budget.toNanos(), TimeUnit.NANOSECONDS)
                .thenComposeAsync(found -> {
                    var state = found.orElseThrow(() -> new IllegalStateException("RELEASE_UNVERIFIED"));
                    return admission.prepare(request, () -> collect(request, actor, world, store, backend, Optional.of(state.control())),
                            world, budget).thenCompose(result -> {
                        if (!(result instanceof ContactAdmission.Passed passed) || !passed.frame().conditions().releasedGenesis())
                            return CompletableFuture.failedFuture(new IllegalStateException("ADMISSION_DENIED " + result));
                        return gameState(backend, request.npc()).orTimeout(budget.toNanos(), TimeUnit.NANOSECONDS).thenApplyAsync(fresh -> {
                            var permit = new GameAdmission(state, passed.frame(), state.control().roleBinding().orElseThrow());
                            if (!found.equals(fresh) || !gameCurrent(request, actor, world, store, backend, permit))
                                throw new IllegalStateException("STATE_CHANGED");
                            return permit;
                        }, world);
                    });
                }, world);
    }

    boolean gameCurrent(Request request, PlayerRef actor, World world, Store<EntityStore> store, StorageRuntime backend,
                        GameAdmission permit) {
        if (closed || backend != storage.get() || backend.state() != StorageRuntime.State.READY) return false;
        if (permit.state().wild()) {
            if (!authority.isCurrent(permit.frame().authority())) return false;
            var fresh = collect(request, actor, world, store, backend, Optional.empty(), true, true);
            return ContactAdmission.sameReleasedFocus(permit.frame(), fresh);
        }
        var fresh = collect(request, actor, world, store, backend, Optional.of(permit.state().control()));
        return ContactAdmission.sameReleasedFocus(permit.frame(), fresh)
                && fresh.conditions().restoration().isPresent()
                && admission.inspectReleasedFocus(request, fresh, Gate.PASS).isEmpty();
    }

    boolean watchGame(Request request, PlayerRef actor, World world, Store<EntityStore> store, StorageRuntime backend,
                      GameAdmission initial) {
        if (initial.state().wild()) return gameCurrent(request, actor, world, store, backend, initial);
        var rules = configuration.get();
        if (closed || backend != storage.get() || backend.state() != StorageRuntime.State.READY || rules == null
                || !rules.config().taming().enabled()
                || !initial.frame().configurationVersion().equals(Optional.of(new StateVersion(configurationEpoch, rules.revision())))
                || !initial.frame().authorization().equals(authorization(request, actor, world, store))) return false;
        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
        var version = subjects.read(request.npc(), world, store);
        if (!version.version().equals(initial.frame().conditions().subjectVersion()) || version.available() != Gate.PASS
                || version.unreserved() != Gate.PASS || ref == null || !ref.isValid()) return false;
        var deployable = DeployableComponent.getComponentType();
        if (deployable == null || store.getComponent(ref, deployable) != null || !nativeLinksClear(ref, store)) return false;
        var scope = roleCoverage(request.npc());
        var expected = Optional.ofNullable(initial.frame().authority().observations().get(EXTERNAL))
                .flatMap(NpcAuthority.Observation::backendVersion);
        return scope.isPresent() && scope.equals(expected);
    }

    private record ReleasedEvidence(NpcControlState control, UUID candidate, Version candidateVersion,
                                    UUID lastSession, Version sessionVersion) {}

    private static CompletableFuture<Optional<ReleasedEvidence>> releasedEvidence(StorageRuntime backend, NpcIdentity npc, Duration budget) {
        return backend.use(repo -> repo.loadNpcControlState(npc).thenCompose(found -> {
            var released = found.filter(NpcControlRuntime::releasedWithRole);
            if (released.isEmpty()) return CompletableFuture.completedFuture(Optional.<ReleasedEvidence>empty());
            return repo.findCandidate(npc).thenCompose(candidate -> candidate
                    .filter(value -> value.snapshot().extensions().isEmpty())
                    .map(value -> previousAttempt(repo, released.orElseThrow(), value))
                    .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty())));
        })).completeOnTimeout(Optional.empty(), budget.toNanos(), TimeUnit.NANOSECONDS);
    }

    private static boolean releasedWithRole(NpcControlState state) {
        return state.roleInstalled() && state.claim().isEmpty() && state.roleBinding().isPresent();
    }

    private static CompletableFuture<Optional<ReleasedEvidence>> previousAttempt(
            TamingRepository repo, NpcControlState released, TamingRepository.StoredCandidate candidate) {
        var id = candidate.snapshot().candidate().candidateId();
        return repo.currentSession(id).thenApply(current -> current.filter(session -> session.snapshot().extensions().isEmpty()
                        && session.snapshot().canStartRetaming(Instant.now()))
                .map(session -> new ReleasedEvidence(released, id, candidate.version(), session.snapshot().sessionId(), session.version())));
    }

    CompletableFuture<String> focusReleasedWolf(Request request, PlayerRef actor, World world, Store<EntityStore> store,
                                                Ref<EntityStore> target, Duration budget) {
        if (releasedContact == null || !store.isInThread()
                || HytaleContactAuthorization.inspectIdentity(request, actor, world, store).actor() != Gate.PASS)
            return CompletableFuture.completedFuture("ACTOR_UNVERIFIED");
        var backend = storage.get();
        if (backend == null || backend.state() != StorageRuntime.State.READY)
            return CompletableFuture.completedFuture("STORAGE_UNAVAILABLE");
        return releasedEvidence(backend, request.npc(), budget).thenComposeAsync(first -> {
            if (first.isEmpty()) return CompletableFuture.completedFuture("RELEASE_OR_ATTEMPT_UNVERIFIED");
            var retained = first.orElseThrow();
            var claim = Optional.of(retained.control());
            var baseline = collect(request, actor, world, store, backend, claim);
            var denied = admission.inspectReleasedFocus(request, baseline, Gate.UNKNOWN);
            if (denied.isPresent()) return CompletableFuture.completedFuture(denied.orElseThrow().toString());
            return admission.beforeFocus(request, budget).thenCompose(before -> {
                if (before != BeforeContactChecks.Outcome.PASS) return CompletableFuture.completedFuture("BEFORE_" + before);
                return releasedEvidence(backend, request.npc(), budget).thenApplyAsync(fresh -> {
                    if (!first.equals(fresh)) return "RELEASE_OR_ATTEMPT_CHANGED";
                    if (!focusCurrent(request, actor, world, store, target, backend, retained, baseline))
                        return "STATE_CHANGED";
                    var started = releasedContact.start(request.npc(), world, store, target, actor, contactRange(),
                            () -> focusCurrent(request, actor, world, store, target, backend, retained, baseline));
                    return started ? "STARTED" : "NATIVE_TARGET_UNAVAILABLE";
                }, world);
            });
        }, world);
    }

    private boolean focusCurrent(Request request, PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target,
                                 StorageRuntime backend, ReleasedEvidence retained, ContactAdmission.Frame baseline) {
        if (closed || !projection.hasAppliedRelease(request.npc(), target, retained.control(), store)) return false;
        var fresh = collect(request, actor, world, store, backend, Optional.of(retained.control()));
        return ContactAdmission.sameReleasedFocus(baseline, fresh) && admission.inspectReleasedFocus(request, fresh, Gate.PASS).isEmpty();
    }

    void invalidateFocus(NpcIdentity npc, Ref<EntityStore> ref, String reason) {
        if (releasedContact != null) releasedContact.invalidate(npc, ref, reason);
        if (predatorFoodCue != null) predatorFoodCue.clear(ref);
    }
    /** Commits the desired Genesis claim after fresh world admission. The outbox is the ECS reconciliation boundary. */
    public CompletableFuture<ControlReceipt> adopt(Request request, UUID successfulSession, Version expected,
                                                   PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        if (request.intent() != Intent.ADOPT) return CompletableFuture.failedFuture(new IllegalArgumentException("Explicit adoption required"));
        return backend.use(repo -> repo.adoptionReceipt(request.operationId(), request.actorId(), request.npc(), successfulSession, expected))
                .thenComposeAsync(prior -> {
                    if (prior.isPresent()) return CompletableFuture.completedFuture(prior.orElseThrow());
                    return prepare(request, actor, world, store, backend, budget, false).thenCompose(result -> {
                        if (!(result instanceof ContactAdmission.Passed passed))
                            return CompletableFuture.failedFuture(new IllegalStateException("Fresh adoption admission denied"));
                        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
                        if (ref == null || !ref.isValid()) return CompletableFuture.failedFuture(new IllegalStateException("NPC unloaded"));
                        var npc = store.getComponent(ref, NPCComponent.getComponentType());
                        boolean retained = passed.frame().conditions().releasedGenesis();
                        var role = npc == null ? null : npc.getRoleName();
                        var catalog = NpcTamingCatalog.bundled();
                        var binding = retained ? catalog.forControlled(role) : catalog.forSource(role);
                        if (binding == null || !projection.qualifies(binding) || roleCoverage(request.npc()).isEmpty())
                            return CompletableFuture.failedFuture(new IllegalStateException("Native role transition is not qualified"));
                        return backend.use(repo -> repo.commitAdoption(request.operationId(), request.actorId(), request.npc(),
                                successfulSession, expected, retained ? Optional.empty() : Optional.of(binding)));
                    });
                }, world);
    }

    public CompletableFuture<TamingRepository.StoredSession> beginRetaming(
            Request request, UUID session, Version released, PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        return prepare(request, actor, world, store, backend, budget, false).thenCompose(result -> {
            if (!(result instanceof ContactAdmission.Passed passed) || !passed.frame().conditions().releasedGenesis())
                return CompletableFuture.failedFuture(new IllegalStateException("Fresh retaming admission denied"));
            return backend.use(repo -> repo.beginRetaming(request.operationId(), request.actorId(), request.npc(), session, released,
                    Instant.now()));
        });
    }

    /** Stops Genesis's own durable claim. No spawn, delete or mutation of another controller. */
    public CompletableFuture<ControlReceipt> release(UUID operation, NpcIdentity npc, Version expected,
                                                      PlayerRef actor, World world, Store<EntityStore> store) {
        if (actor == null) return CompletableFuture.failedFuture(new IllegalArgumentException("Connected owner required"));
        var request = new Request(operation, actor.getUuid(), npc, Intent.OBSERVE);
        var backend = checkedControlActor(request, actor, world, store);
        // Ownership is checked again inside the transaction against this exact NPC and revision.
        return backend.use(repo -> repo.releaseNpc(operation, request.actorId(), npc, expected));
    }

    private StorageRuntime checkedControlActor(Request request, PlayerRef actor, World world, Store<EntityStore> store) {
        var backend = storage.get();
        if (closed || backend == null || !request.npc().provider().equals(PROVIDER)
                || HytaleContactAuthorization.inspectIdentity(request, actor, world, store).actor() != Gate.PASS)
            throw new IllegalStateException("Live control actor or storage unavailable");
        return backend;
    }

    Authorization authorization(Request request,PlayerRef actor,World world,Store<EntityStore> store) {
        return HytaleContactAuthorization.collect(request,actor,world,store,permissions);
    }
    synchronized NpcAuthority.Snapshot refreshExternal(NpcIdentity npc, DeployableComponent deployable) {
        if (closed) throw new IllegalStateException("Control runtime closed");
        return refreshExternal(npc, deployable, null, NpcAuthority.Controller.unknown(), externalSources.collect(npc));
    }

    static boolean nativeLinksClear(Ref<EntityStore> ref, Store<EntityStore> store) {
        var mounts = MountPlugin.getInstance();
        var mountType = mounts == null ? null : mounts.getMountComponentType();
        return mountType != null && store.getComponent(ref, mountType) == null && otherNativeLink(ref, store) == NO_NATIVE_LINK;
    }

    private static NpcAuthority.Controller otherNativeLink(Ref<EntityStore> ref, Store<EntityStore> store) {
        var spawning = SpawningPlugin.get();
        var marker = spawning == null ? null : spawning.getSpawnMarkerReferenceComponentType();
        var beacon = spawning == null ? null : spawning.getSpawnBeaconReferenceComponentType();
        // The NPC-side references survive when the controlling marker or beacon is unloaded.
        if (marker != null && store.getComponent(ref, marker) != null
                || beacon != null && store.getComponent(ref, beacon) != null) return SPAWNER;
        var mounts = MountPlugin.getInstance();
        var mounted = mounts == null ? null : mounts.getMountedComponentType();
        if (mounted != null && store.getComponent(ref, mounted) != null) return MOUNTED;
        var mountedBy = mounts == null ? null : mounts.getMountedByComponentType();
        var riders = mountedBy == null ? null : store.getComponent(ref, mountedBy);
        if (riders != null) {
            if (MOUNT_PASSENGERS == null || riders.getClass() != MountedByComponent.class) return NpcAuthority.Controller.unknown();
            try {
                if (!(MOUNT_PASSENGERS.get(riders) instanceof List<?> passengers)) return NpcAuthority.Controller.unknown();
                for (Object passenger : passengers) {
                    if (!(passenger instanceof Ref<?> rider)) return NpcAuthority.Controller.unknown();
                    if (rider.isValid()) return MOUNTED;
                }
            } catch (IllegalAccessException unavailable) {
                return NpcAuthority.Controller.unknown();
            }
        }
        return marker != null && beacon != null && mounted != null && mountedBy != null
                ? NO_NATIVE_LINK : NpcAuthority.Controller.unknown();
    }

    private static Field mountPassengersField() {
        // The native getter prunes its list. Observation and eligibility checks must not mutate the NPC.
        try (var bytes = MountedByComponent.class.getResourceAsStream("MountedByComponent.class")) {
            if (bytes == null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes()))
                    .equals("3fb7e8c726c53c4d7fa11e68a68b5e3fdfc5686dff0c65c5bb3c8af10c34caa3")) return null;
            var field = MountedByComponent.class.getDeclaredField("passengers");
            return field.getType() == List.class && field.trySetAccessible() ? field : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    private synchronized NpcAuthority.Snapshot refreshExternal(NpcIdentity npc, DeployableComponent deployable,
                                                                NPCMountComponent mount, NpcAuthority.Controller otherLink,
                                                                ExternalNpcControl.Review review) {
        if (closed) throw new IllegalStateException("Control runtime closed");
        boolean externalFacts = review.version().isPresent() || review.ownership().state() == OwnerState.CONFLICT;
        if (externalFacts) {
            publish(external, npc, new NpcAuthority.Observation(Optional.empty(), Optional.of(review.ownership()),
                    Optional.of(review.controller()), review.version()));
        } else {
            withdraw(external, npc);
        }
        if (mount != null) {
            var rider = Optional.ofNullable(mount.getOwnerPlayerRef()).map(PlayerRef::getUuid);
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(ownership(rider)), Optional.of(controller(MOUNT))));
        } else if (deployable == null && otherLink.state() == ClaimState.CLAIMED) {
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(ownership(Optional.empty())), Optional.of(otherLink)));
        } else if (deployable == null && otherLink == NO_NATIVE_LINK) {
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(new Ownership(OwnerState.UNOWNED, Optional.empty())), Optional.of(NO_NATIVE_LINK)));
        } else if (deployable == null) {
            withdraw(nativeControl, npc);
        } else {
            var owner = Optional.ofNullable(deployable.getOwnerUUID());
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(ownership(owner)), Optional.of(controller(DEPLOYABLE))));
        }
        return authority.read(npc);
    }

    private synchronized void refreshGenesis(NpcIdentity npc, StorageRuntime backend, Optional<NpcControlState> reading,
                                             boolean confirmedAbsent) {
        if (closed || createdFixtures.contains(npc)) return;
        var stored = reading.filter(value -> value.npc().equals(npc))
                .filter(value -> backend != null && backend == storage.get() && backend.state() == StorageRuntime.State.READY);
        if (stored.isEmpty()) {
            if (reading.isEmpty() && confirmedAbsent && backend != null && backend == storage.get()
                    && backend.state() == StorageRuntime.State.READY) {
                publish(genesis, npc, new NpcAuthority.Observation(Optional.empty(),
                        Optional.of(new Ownership(OwnerState.UNOWNED, Optional.empty())),
                        Optional.of(new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty()))));
            } else {
                withdraw(genesis, npc);
            }
            return;
        }
        var value = stored.orElseThrow();
        var owner = value.claim().map(record -> ownership(record.owner()))
                .orElseGet(() -> new Ownership(OwnerState.UNOWNED, Optional.empty()));
        var claim = value.claim().map(record -> controller(record.controller()))
                .orElseGet(() -> new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty()));
        publish(genesis, npc, new NpcAuthority.Observation(Optional.empty(), Optional.of(owner),
                Optional.of(claim), Optional.of(new StateVersion(value.storeId(), value.version().revision()))));
    }

    private static Ownership ownership(Optional<UUID> owner) {
        return new Ownership(owner.isPresent() ? OwnerState.OWNED : OwnerState.UNKNOWN, owner);
    }

    private static NpcAuthority.Controller controller(ContentId id) {
        return new NpcAuthority.Controller(ClaimState.CLAIMED, Optional.of(id));
    }

    private void publish(NpcAuthority.Publisher publisher, NpcIdentity npc, NpcAuthority.Observation observation) {
        publisher.publish(npc, authority.read(npc).version(), observation);
    }

    private void withdraw(NpcAuthority.Publisher publisher, NpcIdentity npc) {
        var current = authority.read(npc);
        if (current.observations().containsKey(publisher.id())) publisher.withdraw(npc, current.version());
    }

    private static CompletableFuture<Optional<NpcControlState>> lookupSessionControl(
            StorageRuntime storage, UUID session, Duration budget) {
        if (storage == null) return CompletableFuture.completedFuture(Optional.empty());
        CompletableFuture<Optional<NpcControlState>> result = storage.use(repo -> repo.loadSession(session).thenCompose(saved -> {
            if (saved.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            return repo.loadCandidate(saved.orElseThrow().snapshot().candidateId()).thenCompose(candidate -> {
                if (candidate.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
                return loadControl(repo, candidate.orElseThrow().snapshot().candidate().npc()).thenApply(ControlReading::state);
            });
        }));
        return result.completeOnTimeout(Optional.empty(), budget.toNanos(), TimeUnit.NANOSECONDS)
                .exceptionally(unavailable -> Optional.empty());
    }

    /** Explicit resume only. SQLite data does not fill unknown native authorization or restoration facts. */
    public CompletableFuture<StorageRuntime.ResumedSession> resume(
            UUID operation, UUID session, PlayerRef actor, World world, Store<EntityStore> store,
            StorageRuntime storage, Duration budget) {
        return lookupSessionControl(storage, session, budget).thenCompose(claim ->
                storage.resume(admission, operation, session, actor.getUuid(),
                        request -> collect(request, actor, world, store, storage, claim), world, budget));
    }
    /** Native fear/cooling has no qualified source yet. Keep the explicit entry fail-closed. */
    public CompletableFuture<StorageRuntime.ResumedSession> retry(
            UUID operation, UUID previousSession, UUID nextSession, PlayerRef actor, World world, Store<EntityStore> store,
            StorageRuntime storage, Duration budget) {
        return lookupSessionControl(storage, previousSession, budget).thenCompose(claim ->
                storage.retry(admission, operation, previousSession, nextSession, actor.getUuid(), request ->
                        new dev.ifelse.zirion.genesis.persistence.taming.SessionResumeCoordinator.RetryFrame(
                                collect(request, actor, world, store, storage, claim), Optional.empty()), world, budget, java.time.Clock.systemUTC()));
    }
    private ContactAdmission.Frame collect(Request request, PlayerRef actor, World world, Store<EntityStore> store,
                                           StorageRuntime backend, Optional<NpcControlState> claim) {
        return collect(request, actor, world, store, backend, claim, false, false);
    }

    private ContactAdmission.Frame collect(Request request, PlayerRef actor, World world, Store<EntityStore> store,
                                           StorageRuntime backend, Optional<NpcControlState> claim, boolean confirmedAbsent, boolean wildGame) {
        if (closed || !store.isInThread() || !request.npc().provider().equals(PROVIDER)
                || !request.npc().worldId().equals(world.getWorldConfig().getUuid())
                || world.getEntityStore().getStore() != store) throw new IllegalStateException("Invalid collector scope");
        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
        DeployableComponent deployable = null;
        NPCMountComponent mount = null;
        var otherLink = NpcAuthority.Controller.unknown();
        NPCComponent liveNpc = null;
        if (ref != null && ref.isValid()) {
            var identity = store.getComponent(ref, UUIDComponent.getComponentType());
            if (identity != null && request.npc().entityId().equals(identity.getUuid())) {
                liveNpc = store.getComponent(ref, NPCComponent.getComponentType());
                var type = DeployableComponent.getComponentType();
                var mounts = MountPlugin.getInstance();
                var mountType = mounts == null ? null : mounts.getMountComponentType();
                if (liveNpc != null) {
                    if (type != null) deployable = store.getComponent(ref, type);
                    if (mountType != null) mount = store.getComponent(ref, mountType);
                    if (type != null && mountType != null) otherLink = otherNativeLink(ref, store);
                }
            }
        }
        refreshGenesis(request.npc(), backend, claim, confirmedAbsent);
        var review = externalSources.collect(request.npc());
        // A pinned wild role can serve as fallback provenance when no native controller or ownership is known.
        var wildFingerprint = wildGame && confirmedAbsent && claim.isEmpty() && liveNpc != null
                && deployable == null && mount == null && otherLink == NO_NATIVE_LINK && unclaimedCoverage(review).isPresent()
                ? qualifiedWildBinding(request.npc(), ref, liveNpc, store, backend) : null;
        if (wildFingerprint != null) nativeWild(request.npc());
        var snapshot = refreshExternal(request.npc(), deployable, mount, otherLink, review);
        var subject = subjects.read(request.npc(), world, store);
        var retained = claim.filter(value -> value.npc().equals(request.npc()) && value.roleInstalled());
        var roleName = liveNpc == null ? null : liveNpc.getRoleName();
        boolean releasedGenesis = backend != null && backend == storage.get() && backend.state() == StorageRuntime.State.READY
                && retained.filter(value -> value.claim().isEmpty()
                        && value.roleBinding().filter(pair -> pair.controlled().equals(roleName)).isPresent()).isPresent()
                && snapshot.provenance() != Origin.ADMIN_FIXTURE;
        var available = retained.isPresent() && !releasedGenesis ? Gate.BLOCKED : subject.available();
        boolean subjectReady = subject.available() == Gate.PASS && subject.unreserved() == Gate.PASS
                && subject.version().isPresent();
        var wildBinding = wildFingerprint != null && snapshot.provenance() == Origin.VANILLA_WILD
                && subjectReady && canUseWildFocus(ref, liveNpc, store, world, false)
                ? Optional.of(wildFingerprint) : Optional.<RegistryFingerprint>empty();
        var ownedBinding = roleName == null ? null : ownedBindings.get(roleName);
        var binding = wildBinding.isPresent() ? wildBinding : subjectReady && releasedGenesis && ownedBinding != null
                && projection.hasAppliedRelease(request.npc(), ref, retained.orElseThrow(), store)
                ? Optional.ofNullable(ownedBinding.check(ref, liveNpc, store)) : Optional.<RegistryFingerprint>empty();
        var restoration = binding.flatMap(qualified -> {
            var scope = new RestorationPolicy.Scope(request, subject.version().orElseThrow(), qualified);
            var controlVersion = wildBinding.isPresent() ? snapshot.version() : retained.map(record ->
                    new StateVersion(record.storeId(), record.version().revision())).orElseThrow();
            var result = new RestorationPolicy().qualifyInPlace(scope, new RestorationPolicy.InPlaceEvidence(scope,
                    controlVersion, Gate.PASS, Gate.PASS, wildBinding.isPresent()));
            return result instanceof RestorationPolicy.Ready ready ? Optional.of(ready) : Optional.empty();
        });
        // The two pinned naturally spawned source roles use the adult model and role; Genesis starts them at adult with zero XP.
        var qualified = restoration.isPresent() ? Gate.PASS : Gate.UNKNOWN;
        var conditions = new ContactAdmission.Conditions(request.npc(), subject.version(), available,
                subject.unreserved(), qualified, binding, restoration, qualified, qualified,
                snapshot.provenance() == Origin.ADMIN_FIXTURE, releasedGenesis);
        var config = configuration.get();
        return new ContactAdmission.Frame(snapshot, conditions, authorization(request, actor, world, store),
                config == null ? Optional.empty() : Optional.of(new StateVersion(configurationEpoch, config.revision())),
                config == null ? Gate.UNKNOWN : config.config().taming().enabled() ? Gate.PASS : Gate.BLOCKED);
    }

    private boolean canUseWildFocus(Ref<EntityStore> ref, NPCComponent npc, Store<EntityStore> store, World world,
                                    boolean recoveringThreat) {
        if (!supportsWildRoleStorage(world)) return false;
        var role = npc.getRole();
        var state = store.getComponent(ref, StateSupport.getComponentType());
        var interactions = store.getComponent(ref, InteractionModule.get().getInteractionManagerComponent());
        var cue = WildObservationPage.Cue.fromNativeState(state == null ? null : state.getStateName());
        var roleName = npc.getRoleName();
        boolean canFocus = PredatorFoodCue.canHoldFocus(cue) || recoveringThreat
                && (cue == WildObservationPage.Cue.RESTING || PredatorFoodCue.canRecoverThreat(roleName, cue));
        if (role == null || !canFocus || interactions == null || !role.couldBreatheCached(ref, store)) return false;
        if (!interactions.getChains().isEmpty()) {
            if (!recoveringThreat || cue != WildObservationPage.Cue.COMBAT) return false;
            for (var chain : interactions.getChains().values()) {
                if (!PredatorFoodCue.isNativeAttack(roleName, chain.getInitialRootInteraction().getId())) return false;
            }
        }
        var binding = NpcTamingCatalog.bundled().forSource(roleName);
        return binding != null && projection.qualifies(binding);
    }

    static boolean supportsWildRoleStorage(World world) {
        return world.getWorldConfig().canSaveChunks()
                && world.getChunkStore().getSaver() instanceof IndexedStorageChunkSaver;
    }
    @Override public synchronized void close() {
        closed = true;
        observations.clear();
        if (tamingEmotes != null) tamingEmotes.close();
        if (petActions != null) petActions.close();
        if (petPresentation != null) petPresentation.close();
        petAnimations.close();
        if (bushCamouflage != null) bushCamouflage.close();
        if (predatorFoodCue != null) predatorFoodCue.close();
        if (ownedScan != null) ownedScan.close();
        if (petMovement != null) petMovement.close();
        if (wildObservation != null) wildObservation.close();
        if (releasedContact != null) releasedContact.shutdown();
        if (projection != null) projection.close();
        subjects.close(); permissions.close(); externalSources.close(); authority.close(); createdFixtures.clear(); nativeWild.clear(); ACTIVE.compareAndSet(this, null);
    }
}
