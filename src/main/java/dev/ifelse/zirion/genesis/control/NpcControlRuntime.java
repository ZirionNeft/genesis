package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.control.RestorationPolicy;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.NpcControlState;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.ControlReceipt;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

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
    private volatile boolean closed;
    private NpcControlProjection projection;
    private ReleasedWolfContact releasedContact;
    private NativeFoodPersistence nativeFood;
    private OwnedScanCommand ownedScan;
    private WildObservationCommand wildObservation;
    private ReleasedWolfBinding wolfBinding;
    private Supplier<StorageRuntime> storage = () -> null;

    private NpcControlRuntime(Supplier<ConfigurationRuntime.Snapshot> configuration,ExternalNpcControl externalSources) {
        this.configuration = Objects.requireNonNull(configuration);
        this.externalSources=Objects.requireNonNull(externalSources);externalSources.freeze();
        authority.freeze();
        var checks = new BeforeContactChecks(ForkJoinPool.commonPool()); checks.freeze();
        admission = new ContactAdmission(authority, checks);
    }
    public static NpcControlRuntime install(Supplier<ConfigurationRuntime.Snapshot> configuration) {
        return install(configuration,new ExternalNpcControl(Set.of(ExternalNpcControl.UNCONFIGURED)));
    }
    /** Explicit trusted startup integrations only; default missing coverage remains unknown. */
    public static NpcControlRuntime install(Supplier<ConfigurationRuntime.Snapshot> configuration,ExternalNpcControl externalSources) {
        var runtime = new NpcControlRuntime(configuration,externalSources);
        if (!ACTIVE.compareAndSet(null, runtime)) { runtime.close(); throw new IllegalStateException("Control runtime already installed"); }
        return runtime;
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
    public void installNativeTracking(com.hypixel.hytale.server.core.plugin.JavaPlugin plugin,
                                      Supplier<dev.ifelse.zirion.genesis.persistence.StorageRuntime> storage) {
        this.storage = storage;
        subjects.install(plugin);
        projection = new NpcControlProjection(plugin, storage, this);
        releasedContact = new ReleasedWolfContact(plugin.getLogger());
        nativeFood = new NativeFoodPersistence(plugin);
        plugin.getEntityStoreRegistry().registerSystem(new RetamingDamageSystem(releasedContact));
        var gameplay = new RetamingGameplay(this, releasedContact, storage, plugin.getLogger());
        plugin.getCommandRegistry().registerCommand(new RetamingGameCommand(gameplay));
        ownedScan = new OwnedScanCommand(this, projection, storage, configuration);
        plugin.getCommandRegistry().registerCommand(ownedScan);
        wildObservation = new WildObservationCommand(this, storage, configuration);
        plugin.getCommandRegistry().registerCommand(wildObservation);
        NativeWildOrigins.install(plugin,this,storage);
        if (Boolean.getBoolean("genesis.compatibilityProbe")) {
            plugin.getCommandRegistry().registerCommand(new ContactCheckCommand(this, plugin.getLogger()));
            plugin.getCommandRegistry().registerCommand(new RetamingContactCommand(this, plugin.getLogger(), false));
            plugin.getCommandRegistry().registerCommand(new RetamingContactCommand(this, plugin.getLogger(), true));
        }
    }
    public void startProjection() {
        wolfBinding = ReleasedWolfBinding.qualify();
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
        if (closed) return Optional.empty();
        var review = externalSources.collect(npc);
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
        if (!store.isInThread()) throw new IllegalStateException("World thread required");
        var backend = storage.get();
        return lookupControl(backend, request.npc(), null, budget).thenComposeAsync(claim ->
                admission.prepare(request, () -> collect(request, actor, world, store, backend, claim), world, budget), world);
    }

    double contactRange() {
        var config = configuration.get();
        return config == null ? 0 : config.catalogs().gameplayRules().taming().contactRange().doubleValue();
    }

    NativeFoodPersistence nativeFood() { return nativeFood; }

    TamingRepository.RetamingRules rulesFor(GameAdmission permit) {
        var config = configuration.get();
        if (config == null || !permit.frame().configurationVersion().equals(Optional.of(new StateVersion(configurationEpoch, config.revision()))))
            throw new IllegalStateException("Taming configuration changed");
        var previous = permit.state().session();
        return new TamingRepository.RetamingRules(config.revision(), config.config().taming(),
                previous.snapshot().sessionId(), previous.version());
    }

    record GameState(NpcControlState control, TamingRepository.StoredSession session, boolean currentAttempt) {}

    private static CompletableFuture<Optional<GameState>> gameState(StorageRuntime backend, NpcIdentity npc) {
        return backend.use(repo -> repo.loadNpcControlState(npc).thenCompose(found -> {
            var released = found.filter(state -> state.claim().isEmpty() && state.roleInstalled()
                    && state.roleBinding().filter(ControlRoleBinding.WOLF_BLACK::equals).isPresent());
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

    record GameAdmission(GameState state, ContactAdmission.Frame frame) {}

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
                            var permit = new GameAdmission(state, passed.frame());
                            if (!found.equals(fresh) || !gameCurrent(request, actor, world, store, backend, permit))
                                throw new IllegalStateException("STATE_CHANGED");
                            return permit;
                        }, world);
                    });
                }, world);
    }

    boolean gameCurrent(Request request, PlayerRef actor, World world, Store<EntityStore> store, StorageRuntime backend,
                        GameAdmission permit) {
        if (closed) return false;
        var fresh = collect(request, actor, world, store, backend, Optional.of(permit.state().control()));
        return ContactAdmission.sameReleasedFocus(permit.frame(), fresh)
                && fresh.conditions().restoration().isPresent()
                && admission.inspectReleasedFocus(request, fresh, Gate.PASS).isEmpty();
    }

    boolean watchGame(Request request, PlayerRef actor, World world, Store<EntityStore> store, StorageRuntime backend,
                      GameAdmission initial) {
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
        if (deployable == null || store.getComponent(ref, deployable) != null) return false;
        var scope = roleCoverage(request.npc());
        var expected = Optional.ofNullable(initial.frame().authority().observations().get(EXTERNAL))
                .flatMap(NpcAuthority.Observation::backendVersion);
        return scope.isPresent() && scope.equals(expected);
    }

    private record ReleasedEvidence(NpcControlState control, UUID candidate, Version candidateVersion,
                                    UUID lastSession, Version sessionVersion) {}

    private static CompletableFuture<Optional<ReleasedEvidence>> releasedEvidence(StorageRuntime backend, NpcIdentity npc, Duration budget) {
        return backend.use(repo -> repo.loadNpcControlState(npc).thenCompose(found -> {
            var released = found.filter(state -> state.roleInstalled() && state.claim().isEmpty()
                    && state.roleBinding().filter(ControlRoleBinding.WOLF_BLACK::equals).isPresent());
            if (released.isEmpty()) return CompletableFuture.completedFuture(Optional.<ReleasedEvidence>empty());
            return repo.findCandidate(npc).thenCompose(candidate -> candidate
                    .filter(value -> value.snapshot().extensions().isEmpty())
                    .map(value -> previousAttempt(repo, released.orElseThrow(), value))
                    .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty())));
        })).completeOnTimeout(Optional.empty(), budget.toNanos(), TimeUnit.NANOSECONDS);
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

    boolean cancelFocus(PlayerRef actor, World world) {
        return releasedContact != null && releasedContact.cancel(actor, world);
    }

    void invalidateFocus(NpcIdentity npc, Ref<EntityStore> ref, String reason) {
        if (releasedContact != null) releasedContact.invalidate(npc, ref, reason);
    }
    /** Commits the desired Genesis claim after fresh world admission. The outbox is the ECS reconciliation boundary. */
    public CompletableFuture<ControlReceipt> adopt(Request request, UUID successfulSession, Version expected,
                                                   PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        if (request.intent() != Intent.ADOPT) return CompletableFuture.failedFuture(new IllegalArgumentException("Explicit adoption required"));
        return backend.use(repo -> repo.adoptionReceipt(request.operationId(), request.actorId(), request.npc(), successfulSession, expected))
                .thenComposeAsync(prior -> {
                    if (prior.isPresent()) return CompletableFuture.completedFuture(prior.orElseThrow());
                    return prepare(request, actor, world, store, budget).thenCompose(result -> {
                        if (!(result instanceof ContactAdmission.Passed passed))
                            return CompletableFuture.failedFuture(new IllegalStateException("Fresh adoption admission denied"));
                        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
                        if (ref == null || !ref.isValid()) return CompletableFuture.failedFuture(new IllegalStateException("NPC unloaded"));
                        var npc = store.getComponent(ref, NPCEntity.getComponentType());
                        boolean retained = passed.frame().conditions().releasedGenesis();
                        var binding = Arrays.stream(ControlRoleBinding.values()).filter(pair -> npc != null
                                && (retained ? pair.controlled() : pair.source()).equals(npc.getRoleName())).findFirst();
                        if (binding.isEmpty() || roleCoverage(request.npc()).isEmpty())
                            return CompletableFuture.failedFuture(new IllegalStateException("Native role transition is not qualified"));
                        return backend.use(repo -> repo.commitAdoption(request.operationId(), request.actorId(), request.npc(),
                                successfulSession, expected, retained ? Optional.empty() : binding));
                    });
                }, world);
    }

    public CompletableFuture<dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredSession> beginRetaming(
            Request request, UUID session, Version released, PlayerRef actor, World world, Store<EntityStore> store, Duration budget) {
        var backend = checkedControlActor(request, actor, world, store);
        return prepare(request, actor, world, store, budget).thenCompose(result -> {
            if (!(result instanceof ContactAdmission.Passed passed) || !passed.frame().conditions().releasedGenesis())
                return CompletableFuture.failedFuture(new IllegalStateException("Fresh retaming admission denied"));
            return backend.use(repo -> repo.beginRetaming(request.operationId(), request.actorId(), request.npc(), session, released,
                    java.time.Instant.now()));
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
        return refreshExternal(npc, deployable, false);
    }

    private synchronized NpcAuthority.Snapshot refreshExternal(NpcIdentity npc, DeployableComponent deployable, boolean nativeScope) {
        if (closed) throw new IllegalStateException("Control runtime closed");
        var review = externalSources.collect(npc);
        boolean externalFacts = review.version().isPresent() || review.ownership().state() == OwnerState.CONFLICT;
        if (externalFacts) {
            publish(external, npc, new NpcAuthority.Observation(Optional.empty(), Optional.of(review.ownership()),
                    Optional.of(review.controller()), review.version()));
        } else {
            withdraw(external, npc);
        }
        if (deployable == null && nativeScope) {
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(new Ownership(OwnerState.UNOWNED, Optional.empty())),
                    Optional.of(new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty()))));
        } else if (deployable == null) {
            withdraw(nativeControl, npc);
        } else {
            var owner = Optional.ofNullable(deployable.getOwnerUUID());
            publish(nativeControl, npc, new NpcAuthority.Observation(Optional.empty(),
                    Optional.of(ownership(owner)), Optional.of(controller(DEPLOYABLE))));
        }
        return authority.read(npc);
    }

    private synchronized void refreshGenesis(NpcIdentity npc, StorageRuntime backend, Optional<NpcControlState> reading) {
        if (closed || createdFixtures.contains(npc)) return;
        var stored = reading.filter(value -> value.npc().equals(npc))
                .filter(value -> backend != null && backend == storage.get() && backend.state() == StorageRuntime.State.READY);
        if (stored.isEmpty()) {
            withdraw(genesis, npc);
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

    private static CompletableFuture<Optional<NpcControlState>> lookupControl(
            StorageRuntime storage, NpcIdentity npc, UUID session, Duration budget) {
        if (storage == null) return CompletableFuture.completedFuture(Optional.empty());
        var result = storage.use(repo -> {
            if (npc != null) return loadRetamingEvidence(repo, npc);
            return repo.loadSession(session).thenCompose(saved -> saved.isEmpty()
                    ? CompletableFuture.completedFuture(Optional.empty())
                    : repo.loadCandidate(saved.orElseThrow().snapshot().candidateId()).thenCompose(candidate -> candidate.isEmpty()
                            ? CompletableFuture.completedFuture(Optional.empty())
                            : loadRetamingEvidence(repo, candidate.orElseThrow().snapshot().candidate().npc())));
        });
        return result.completeOnTimeout(Optional.empty(), budget.toNanos(), TimeUnit.NANOSECONDS)
                .exceptionally(unavailable -> Optional.empty());
    }

    private static CompletableFuture<Optional<NpcControlState>> loadRetamingEvidence(
            dev.ifelse.zirion.genesis.persistence.taming.TamingRepository repo, NpcIdentity npc) {
        return repo.loadNpcControlState(npc).thenCompose(found -> {
            if (found.isEmpty() || !found.orElseThrow().roleInstalled() || found.orElseThrow().claim().isPresent())
                return CompletableFuture.completedFuture(found);
            return repo.findCandidate(npc).thenApply(candidate -> candidate
                    .filter(value -> value.snapshot().extensions().isEmpty()).isPresent() ? found : Optional.empty());
        });
    }

    /** Explicit resume only. SQLite data does not fill unknown native authorization or restoration facts. */
    public CompletableFuture<dev.ifelse.zirion.genesis.persistence.StorageRuntime.ResumedSession> resume(
            UUID operation, UUID session, PlayerRef actor, World world, Store<EntityStore> store,
            dev.ifelse.zirion.genesis.persistence.StorageRuntime storage, Duration budget) {
        return lookupControl(storage, null, session, budget).thenCompose(claim ->
                storage.resume(admission, operation, session, actor.getUuid(),
                        request -> collect(request, actor, world, store, storage, claim), world, budget));
    }
    /** Native fear/cooling has no qualified source yet. Keep the explicit entry fail-closed. */
    public CompletableFuture<dev.ifelse.zirion.genesis.persistence.StorageRuntime.ResumedSession> retry(
            UUID operation, UUID previousSession, UUID nextSession, PlayerRef actor, World world, Store<EntityStore> store,
            dev.ifelse.zirion.genesis.persistence.StorageRuntime storage, Duration budget) {
        return lookupControl(storage, null, previousSession, budget).thenCompose(claim ->
                storage.retry(admission, operation, previousSession, nextSession, actor.getUuid(), request ->
                        new dev.ifelse.zirion.genesis.persistence.taming.SessionResumeCoordinator.RetryFrame(
                                collect(request, actor, world, store, storage, claim), Optional.empty()), world, budget, java.time.Clock.systemUTC()));
    }
    private ContactAdmission.Frame collect(Request request, PlayerRef actor, World world, Store<EntityStore> store,
                                           StorageRuntime backend, Optional<NpcControlState> claim) {
        if (closed || !store.isInThread() || !request.npc().provider().equals(PROVIDER)
                || !request.npc().worldId().equals(world.getWorldConfig().getUuid())
                || world.getEntityStore().getStore() != store) throw new IllegalStateException("Invalid collector scope");
        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
        DeployableComponent deployable = null;
        boolean nativeScope = false;
        NPCEntity liveNpc = null;
        if (ref != null && ref.isValid()) {
            var identity = store.getComponent(ref, UUIDComponent.getComponentType());
            if (identity != null && request.npc().entityId().equals(identity.getUuid())) {
                liveNpc = store.getComponent(ref, NPCEntity.getComponentType());
                var type = DeployableComponent.getComponentType();
                if (type != null && liveNpc != null) {
                    nativeScope = true;
                    deployable = store.getComponent(ref, type);
                }
            }
        }
        refreshGenesis(request.npc(), backend, claim);
        var snapshot = refreshExternal(request.npc(), deployable, nativeScope);
        var subject = subjects.read(request.npc(), world, store);
        var retained = claim.filter(value -> value.npc().equals(request.npc()) && value.roleInstalled());
        var roleName = liveNpc == null ? null : liveNpc.getRoleName();
        boolean releasedGenesis = backend != null && backend == storage.get() && backend.state() == StorageRuntime.State.READY
                && retained.filter(value -> value.claim().isEmpty()
                        && value.roleBinding().filter(pair -> pair.controlled().equals(roleName)).isPresent()).isPresent()
                && snapshot.provenance() != Origin.ADMIN_FIXTURE;
        var available = retained.isPresent() && !releasedGenesis ? Gate.BLOCKED : subject.available();
        var binding = releasedGenesis && wolfBinding != null && projection.hasAppliedRelease(request.npc(), ref, retained.orElseThrow(), store)
                && subject.version().isPresent() && subject.available() == Gate.PASS && subject.unreserved() == Gate.PASS
                ? Optional.ofNullable(wolfBinding.check(ref, liveNpc, store)) : Optional.<dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint>empty();
        var restoration = binding.flatMap(qualified -> {
            var record = retained.orElseThrow();
            var scope = new RestorationPolicy.Scope(request, subject.version().orElseThrow(), qualified);
            var result = new RestorationPolicy().qualifyInPlace(scope, new RestorationPolicy.InPlaceEvidence(scope,
                    new StateVersion(record.storeId(), record.version().revision()), Gate.PASS, Gate.PASS));
            return result instanceof RestorationPolicy.Ready ready ? Optional.of(ready) : Optional.empty();
        });
        // Age is retained on the live Genesis creature. No native transfer or first-adoption age initialization occurs.
        var qualified = restoration.isPresent() ? Gate.PASS : Gate.UNKNOWN;
        var conditions = new ContactAdmission.Conditions(request.npc(), subject.version(), available,
                subject.unreserved(), qualified, binding, restoration, qualified, qualified,
                snapshot.provenance() == Origin.ADMIN_FIXTURE, releasedGenesis);
        var config = configuration.get();
        return new ContactAdmission.Frame(snapshot, conditions, authorization(request, actor, world, store),
                config == null ? Optional.empty() : Optional.of(new StateVersion(configurationEpoch, config.revision())),
                config == null ? Gate.UNKNOWN : config.config().taming().enabled() ? Gate.PASS : Gate.BLOCKED);
    }
    @Override public synchronized void close() {
        closed = true;
        if (ownedScan != null) ownedScan.close();
        if (wildObservation != null) wildObservation.close();
        if (releasedContact != null) releasedContact.shutdown();
        if (projection != null) projection.close();
        subjects.close(); permissions.close(); externalSources.close(); authority.close(); createdFixtures.clear(); nativeWild.clear(); ACTIVE.compareAndSet(this, null);
    }
}
