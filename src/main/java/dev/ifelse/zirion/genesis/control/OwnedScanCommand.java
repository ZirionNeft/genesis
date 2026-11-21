package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.knowledge.DisclosureAccess;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.NpcControlState;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredCandidate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Timed scan of an already adopted NPC. No client-supplied subject, genes or timestamps. */
final class OwnedScanCommand extends AbstractPlayerCommand {
    private static final String PERMISSION = "genesis.research.scan";
    private final NpcControlRuntime control;
    private final NpcControlProjection projection;
    private final Supplier<StorageRuntime> storage;
    private final Supplier<ConfigurationRuntime.Snapshot> configuration;
    private final Map<UUID, Scan> active = new ConcurrentHashMap<>();
    private final RequiredArg<String> action =
            withRequiredArg("action", "server.genesis.scan.action", ArgTypes.STRING);

    private record Scan(PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target,
                        Request request, ConfigurationRuntime.Snapshot configuration, StorageRuntime storage,
                        StateVersion external, double range, AtomicBoolean committing) {}
    private record Target(StoredCandidate candidate, NpcControlState ownership, Instant nextStart) {}

    OwnedScanCommand(NpcControlRuntime control, NpcControlProjection projection, Supplier<StorageRuntime> storage,
                     Supplier<ConfigurationRuntime.Snapshot> configuration) {
        super("genesisscan", "server.genesis.scan.description");
        this.control = control;
        this.projection = projection;
        this.storage = storage;
        this.configuration = configuration;
        requirePermission(PERMISSION);
    }

    @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player,
                                     PlayerRef actor, World world) {
        switch (action.get(context).toLowerCase(java.util.Locale.ROOT)) {
            case "start" -> start(context, actor, world, store);
            case "cancel" -> {
                var scan = active.get(actor.getUuid());
                if (scan != null && scan.committing().get()) {
                    report(context, "busy");
                    return;
                }
                boolean cancelled = scan != null && scan.actor() == actor && scan.world() == world
                        && active.remove(actor.getUuid(), scan);
                report(context, cancelled ? "cancelled" : "idle");
            }
            default -> report(context, "usage");
        }
    }

    private void start(CommandContext context, PlayerRef actor, World world, Store<EntityStore> store) {
        var config = configuration.get();
        var backend = storage.get();
        if (config == null || backend == null || backend.state() != StorageRuntime.State.READY) {
            report(context, "denied");
            return;
        }
        double range = config.catalogs().gameplayRules().taming().contactRange().doubleValue();
        var target = TargetUtil.getTargetEntity(actor.getReference(), (float)range, store);
        if (target == null || !target.isValid() || store.getComponent(target, NPCEntity.getComponentType()) == null) {
            report(context, "denied");
            return;
        }
        var uuid = store.getComponent(target, UUIDComponent.getComponentType());
        var npc = uuid == null ? null : new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
        var external = npc == null ? null : control.roleCoverage(npc).orElse(null);
        if (external == null) {
            report(context, "denied");
            return;
        }
        var request = new Request(UUID.randomUUID(), actor.getUuid(), npc, Intent.ADOPT);
        var scan = new Scan(actor, world, store, target, request, config, backend, external, range, new AtomicBoolean());
        if (active.putIfAbsent(actor.getUuid(), scan) != null) {
            report(context, "busy");
            return;
        }
        var policy = config.knowledgeService();
        backend.use(repo -> repo.findCandidate(npc).thenCombine(repo.loadNpcControlState(npc),
                (candidate, ownership) -> new Target(candidate.orElseThrow(), ownership.orElseThrow(), Instant.MIN)))
                .thenCombine(backend.useKnowledge(policy, repo -> repo.nextScanStart(actor.getUuid())),
                        (found, next) -> new Target(found.candidate(), found.ownership(), next))
                .whenCompleteAsync((found, failure) -> {
                    if (!isActive(scan)) return;
                    if (failure != null || !valid(scan, found.ownership()) || !found.candidate().snapshot().extensions().isEmpty()) {
                        finish(context, scan, "denied");
                        return;
                    }
                    var started = Instant.now();
                    if (started.isBefore(found.nextStart())) {
                        finish(context, scan, "cooldown");
                        return;
                    }
                    report(context, "started");
                    tick(context, scan, found, started, System.nanoTime());
                }, world);
    }

    private void tick(CommandContext context, Scan scan, Target found, Instant started, long startedNanos) {
        if (!isActive(scan)) return;
        if (!valid(scan, found.ownership())) {
            finish(context, scan, "cancelled");
            return;
        }
        var rules = scan.configuration().catalogs().gameplayRules().geneticScan();
        if (System.nanoTime() - startedNanos < rules.duration().toNanos()) {
            scan.world().scheduleAfter(() -> tick(context, scan, found, started, startedNanos), 250, TimeUnit.MILLISECONDS);
            return;
        }
        var candidate = found.candidate().snapshot().candidate();
        var blueprint = new GenesisBlueprint(candidate.replay().context().catalogs().expressionRules().references(),
                candidate.form().historicalForm(), candidate.genome(), candidate.replay().request().seed(), List.of());
        var subject = new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, candidate.candidateId());
        var access = new DisclosureAccess(scan.actor().getUuid(), subject, found.ownership().version().revision(),
                Set.of(DisclosureAccess.Permission.RECORD_ANALYSIS));
        var fence = TamingRepository.ownerPrecondition(found.ownership(), scan.actor().getUuid());
        if (!isActive(scan)) return;
        scan.committing().set(true);
        var completed = Instant.now();
        scan.storage().useKnowledge(scan.configuration().knowledgeService(), repo -> repo.completeScan(
                scan.request().operationId(), blueprint, access, started, completed, fence))
                .whenCompleteAsync((revision, failure) -> {
                    if (active.remove(scan.actor().getUuid(), scan) && valid(scan, found.ownership()))
                        report(context, failure == null ? "complete" : "denied");
                }, scan.world());
    }

    private boolean valid(Scan scan, NpcControlState state) {
        var target = scan.target();
        var store = scan.store();
        var actor = scan.actor();
        var npc = scan.request().npc();
        if (storage.get() != scan.storage() || configuration.get() != scan.configuration()
                || HytaleContactAuthorization.inspectIdentity(scan.request(), actor, scan.world(), store).actor() != Gate.PASS
                || !PermissionsModule.get().hasPermission(actor.getUuid(), PERMISSION, false)
                || !target.isValid() || target.getStore() != store || !target.equals(scan.world().getEntityStore().getRefFromUUID(npc.entityId()))
                || !state.npc().equals(npc) || !state.roleInstalled()
                || state.claim().filter(claim -> claim.owner().equals(Optional.of(actor.getUuid()))
                        && claim.controller().equals(WildAdoptionPolicy.GENESIS_CONTROLLER)).isEmpty()
                || store.getComponent(target, DeathComponent.getComponentType()) != null
                || store.getComponent(actor.getReference(), DeathComponent.getComponentType()) != null
                || store.getComponent(target, DeployableComponent.getComponentType()) != null
                || !projection.hasAppliedOwner(target, state, actor.getUuid(), store)
                || control.roleCoverage(npc).filter(scan.external()::equals).isEmpty()) return false;
        var entity = store.getComponent(target, NPCEntity.getComponentType());
        return entity != null && state.roleBinding().filter(binding -> binding.controlled().equals(entity.getRoleName())).isPresent()
                && ReleasedWolfContact.distance(store, target, actor.getReference()) <= scan.range()
                && TargetUtil.getTargetEntity(actor.getReference(), (float)scan.range(), store) == target;
    }

    private boolean isActive(Scan scan) { return active.get(scan.actor().getUuid()) == scan; }

    private void finish(CommandContext context, Scan scan, String state) {
        if (active.remove(scan.actor().getUuid(), scan)) report(context, state);
    }

    private static void report(CommandContext context, String state) {
        context.sendMessage(Message.translation("server.genesis.scan." + state));
    }

    void close() { active.clear(); }
}
