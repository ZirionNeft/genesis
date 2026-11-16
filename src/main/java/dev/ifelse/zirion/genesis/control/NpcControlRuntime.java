package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.modules.entitystats.asset.DefaultEntityStatTypes;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.time.Duration;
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
    private static final AtomicReference<NpcControlRuntime> ACTIVE = new AtomicReference<>();
    private final NpcAuthority authority = new NpcAuthority(Map.of(CREATION, Set.of(NpcAuthority.Domain.PROVENANCE),
            GENESIS, Set.of(NpcAuthority.Domain.OWNERSHIP, NpcAuthority.Domain.CONTROL),
            EXTERNAL, Set.of(NpcAuthority.Domain.OWNERSHIP, NpcAuthority.Domain.CONTROL)));
    private final NpcAuthority.Publisher creation = authority.enroll(CREATION), genesis = authority.enroll(GENESIS);
    private final Set<NpcIdentity> createdFixtures = new HashSet<>();
    private final UUID configurationEpoch = UUID.randomUUID();
    private final Supplier<ConfigurationRuntime.Snapshot> configuration;
    private final ContactAdmission admission;
    private boolean closed;

    private NpcControlRuntime(Supplier<ConfigurationRuntime.Snapshot> configuration) {
        this.configuration = Objects.requireNonNull(configuration);
        // Missing native/external ownership integrations intentionally publish nothing.
        authority.freeze();
        var checks = new BeforeContactChecks(ForkJoinPool.commonPool()); checks.freeze();
        admission = new ContactAdmission(authority, checks);
    }
    public static NpcControlRuntime install(Supplier<ConfigurationRuntime.Snapshot> configuration) {
        var runtime = new NpcControlRuntime(configuration);
        if (!ACTIVE.compareAndSet(null, runtime)) { runtime.close(); throw new IllegalStateException("Control runtime already installed"); }
        return runtime;
    }
    public static Optional<NpcAuthority.Snapshot> inspect(NpcIdentity npc) {
        var current = ACTIVE.get(); return current == null ? Optional.empty() : Optional.of(current.authority.read(npc));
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
        return admission.prepare(request, () -> collect(request, actor, world, store), world, budget);
    }
    /** Explicit resume only. SQLite data does not fill unknown native authorization or restoration facts. */
    public CompletableFuture<dev.ifelse.zirion.genesis.persistence.StorageRuntime.ResumedSession> resume(
            UUID operation, UUID session, PlayerRef actor, World world, Store<EntityStore> store,
            dev.ifelse.zirion.genesis.persistence.StorageRuntime storage, Duration budget) {
        return storage.resume(admission, operation, session, actor.getUuid(), request -> collect(request, actor, world, store), world, budget);
    }
    private ContactAdmission.Frame collect(Request request, PlayerRef actor, World world, Store<EntityStore> store) {
        if (closed || !store.isInThread() || !request.npc().provider().equals(PROVIDER)
                || !request.npc().worldId().equals(world.getWorldConfig().getUuid())) throw new IllegalStateException("Invalid collector scope");
        var snapshot = authority.read(request.npc());
        var ref = world.getEntityStore().getRefFromUUID(request.npc().entityId());
        Gate available = Gate.BLOCKED, unreserved = Gate.UNKNOWN;
        if (ref != null && ref.isValid()) {
            var identity = store.getComponent(ref, UUIDComponent.getComponentType()); var npc = store.getComponent(ref, NPCEntity.getComponentType());
            var stats = store.getComponent(ref, EntityStatMap.getComponentType());
            if (identity != null && identity.getUuid().equals(request.npc().entityId()) && npc != null && stats != null
                    && stats.get(DefaultEntityStatTypes.getHealth()) != null && Float.isFinite(stats.get(DefaultEntityStatTypes.getHealth()).get())
                    && stats.get(DefaultEntityStatTypes.getHealth()).get() > 0 && store.getComponent(ref, DeathComponent.getComponentType()) == null
                    && store.getComponent(ref, Frozen.getComponentType()) == null) {
                available = Gate.PASS; unreserved = npc.isReserved() ? Gate.BLOCKED : Gate.PASS;
            }
        }
        var conditions = new ContactAdmission.Conditions(request.npc(), Optional.empty(), available, unreserved, Gate.UNKNOWN, Optional.empty(), Optional.empty(),
                Gate.UNKNOWN, Gate.UNKNOWN, snapshot.provenance() == Origin.ADMIN_FIXTURE);
        var config = configuration.get();
        return new ContactAdmission.Frame(snapshot, conditions, HytaleContactAuthorization.collect(request, actor, world, store),
                config == null ? Optional.empty() : Optional.of(new StateVersion(configurationEpoch, config.revision())),
                config == null ? Gate.UNKNOWN : config.config().taming().enabled() ? Gate.PASS : Gate.BLOCKED);
    }
    @Override public synchronized void close() {
        closed = true; authority.close(); createdFixtures.clear(); ACTIVE.compareAndSet(this, null);
    }
}
