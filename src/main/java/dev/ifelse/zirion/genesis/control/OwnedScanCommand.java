package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.system.OptionalArg;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.knowledge.DisclosureAccess;
import dev.ifelse.zirion.genesis.core.knowledge.GeneFilter;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.knowledge.KnowledgeRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.NpcControlState;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredCandidate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Timed scan of an already adopted NPC. No client-supplied subject, genes or timestamps. */
final class OwnedScanCommand extends AbstractPlayerCommand {
    static final String PERMISSION = "genesis.research.scan";
    private final NpcControlRuntime control;
    private final NpcControlProjection projection;
    private final Supplier<StorageRuntime> storage;
    private final Supplier<ConfigurationRuntime.Snapshot> configuration;
    private final Map<UUID, Scan> active = new ConcurrentHashMap<>();
    private final RequiredArg<String> action =
            withRequiredArg("action", "server.genesis.scan.action", ArgTypes.STRING);
    private final OptionalArg<String> gene = withOptionalArg("gene", "server.genesis.scan.filterArgument", ArgTypes.STRING);

    private record Pet(PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target,
                        Request request, ConfigurationRuntime.Snapshot configuration, StorageRuntime storage,
                        StateVersion external, double range, NpcControlRuntime.ActivePet activePet) {}
    private record Scan(Pet pet, AtomicBoolean committing) {}
    private record Target(StoredCandidate candidate, NpcControlState ownership) {
        GenesisBlueprint blueprint() {
            var record = candidate.snapshot().candidate();
            return new GenesisBlueprint(record.replay().context().catalogs().expressionRules().references(),
                    record.form().historicalForm(), record.genome(), record.replay().request().seed(), List.of());
        }

        DisclosureAccess access(PlayerRef actor, DisclosureAccess.Permission... permissions) {
            var subject = new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, candidate.snapshot().candidate().candidateId());
            return new DisclosureAccess(actor.getUuid(), subject, ownership.version().revision(), Set.of(permissions));
        }
    }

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
            case "start" -> start(context, select(actor, world, store));
            case "card" -> readTarget(context::sendMessage, select(actor, world, store), Optional.empty(), false);
            case "export" -> readTarget(context::sendMessage, select(actor, world, store), Optional.empty(), true);
            case "filter" -> {
                GeneFilter filter;
                try {
                    if (!gene.provided(context)) { report(context, "usage"); return; }
                    filter = GeneFilter.parse(gene.get(context));
                } catch (IllegalArgumentException invalid) {
                    report(context, "usage");
                    return;
                }
                readTarget(context::sendMessage, select(actor, world, store), Optional.of(filter), false);
            }
            case "cancel" -> {
                var scan = active.get(actor.getUuid());
                if (scan != null && scan.committing().get()) {
                    report(context, "busy");
                    return;
                }
                boolean cancelled = scan != null && scan.pet().actor() == actor && scan.pet().world() == world
                        && active.remove(actor.getUuid(), scan);
                report(context, cancelled ? "cancelled" : "idle");
            }
            default -> report(context, "usage");
        }
    }

    private Pet select(PlayerRef actor, World world, Store<EntityStore> store) {
        return select(actor, world, store, null);
    }

    private Pet select(PlayerRef actor, World world, Store<EntityStore> store, NpcControlRuntime.ActivePet selected) {
        return select(actor, world, store, selected == null ? null : selected.target(), selected);
    }

    private Pet select(PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> aimed,
                       NpcControlRuntime.ActivePet selected) {
        var config = configuration.get();
        var backend = storage.get();
        if (config == null || backend == null || backend.state() != StorageRuntime.State.READY) return null;

        double range = config.catalogs().gameplayRules().taming().contactRange().doubleValue();
        var target = aimed != null ? aimed : TargetUtil.getTargetEntity(actor.getReference(), (float)range, store);
        if (target == null || !target.isValid() || target.getStore() != store
                || store.getComponent(target, NPCComponent.getComponentType()) == null) return null;

        var uuid = store.getComponent(target, UUIDComponent.getComponentType());
        if (uuid == null) return null;
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
        var external = control.roleCoverage(npc).orElse(null);
        if (external == null) return null;

        var request = new Request(UUID.randomUUID(), actor.getUuid(), npc, Intent.ADOPT);
        return new Pet(actor, world, store, target, request, config, backend, external, range, selected);
    }

    private CompletableFuture<Target> loadTarget(Pet pet) {
        var npc = pet.request().npc();
        return pet.storage().use(repo -> repo.findCandidate(npc).thenCombine(repo.loadNpcControlState(npc),
                (candidate, ownership) -> new Target(candidate.orElseThrow(), ownership.orElseThrow())));
    }

    private void start(CommandContext context, Pet pet) {
        if (pet == null) {
            report(context, "denied");
            return;
        }
        var scan = new Scan(pet, new AtomicBoolean());
        if (active.putIfAbsent(pet.actor().getUuid(), scan) != null) {
            report(context, "busy");
            return;
        }
        var policy = pet.configuration().knowledgeService();
        var deadline = pet.storage().useKnowledge(policy, repo -> repo.nextScanStart(pet.actor().getUuid()));
        loadTarget(pet).thenCombine(deadline, Map::entry).whenCompleteAsync((found, failure) -> {
            if (!isActive(scan)) return;
            if (failure != null || !canRead(pet, found.getKey())) {
                finish(context, scan, "denied");
                return;
            }
            var started = Instant.now();
            if (started.isBefore(found.getValue())) {
                finish(context, scan, "cooldown");
                return;
            }
            report(context, "started");
            tick(context, scan, found.getKey(), started, System.nanoTime());
        }, pet.world());
    }

    private void tick(CommandContext context, Scan scan, Target found, Instant started, long startedNanos) {
        if (!isActive(scan)) return;
        var pet = scan.pet();
        if (!valid(pet, found.ownership())) {
            finish(context, scan, "cancelled");
            return;
        }
        var rules = pet.configuration().catalogs().gameplayRules().geneticScan();
        if (System.nanoTime() - startedNanos < rules.duration().toNanos()) {
            try {
                control.scheduleOnWorld(pet.world(), () -> tick(context, scan, found, started, startedNanos),
                        250, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                finish(context, scan, "cancelled");
            }
            return;
        }
        var access = found.access(pet.actor(), DisclosureAccess.Permission.RECORD_ANALYSIS);
        var fence = TamingRepository.ownerPrecondition(found.ownership(), pet.actor().getUuid());
        if (!isActive(scan)) return;
        scan.committing().set(true);
        var completed = Instant.now();
        pet.storage().useKnowledge(pet.configuration().knowledgeService(), repo -> repo.completeScan(
                pet.request().operationId(), found.blueprint(), access, started, completed, fence))
                .whenCompleteAsync((revision, failure) -> {
                    if (!active.remove(pet.actor().getUuid(), scan) || !valid(pet, found.ownership())) return;
                    report(context, failure == null ? "complete" : "denied");
                    if (failure == null) showCard(context::sendMessage, pet, found, Optional.empty());
                }, pet.world());
    }

    void openCard(Consumer<Message> feedback, PlayerRef actor, World world, Store<EntityStore> store,
                  NpcControlRuntime.ActivePet selected) {
        readTarget(feedback, select(actor, world, store, selected), Optional.empty(), false);
    }

    /** Read Animal selects by aim, with the same authorization as the pet's card command. */
    boolean tryReadPet(Consumer<Message> feedback, PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target) {
        double range = control.contactRange();
        if (range <= 0) return false;
        if (target == null) target = TargetUtil.getTargetEntity(actor.getReference(), (float) range, store);
        var owner = control.projectedPet(target, store);
        if (owner == null || !owner.owner().equals(actor.getUuid())) return false;
        if (actor.hasPermission(PERMISSION, false)) {
            readTarget(feedback, select(actor, world, store, target, null), Optional.empty(), false);
        } else {
            report(feedback, "denied");
        }
        return true;
    }

    private void readTarget(Consumer<Message> feedback, Pet pet, Optional<GeneFilter> filter, boolean export) {
        if (pet == null) {
            report(feedback, "denied");
            return;
        }
        loadTarget(pet).whenCompleteAsync((found, failure) -> {
            if (failure != null || !canRead(pet, found)) {
                report(feedback, "denied");
                return;
            }
            if (export) {
                var access = found.access(pet.actor(), DisclosureAccess.Permission.READ_FULL_CODE,
                        DisclosureAccess.Permission.EXPORT_OWN_CODE);
                deliver(feedback, pet, found, repo -> repo.exportOwnCode(found.blueprint(), access), code -> {
                    var ref = pet.actor().getReference();
                    var player = pet.store().getComponent(ref, Player.getComponentType());
                    if (player != null) player.getPageManager().openCustomPage(ref, pet.store(), new GenesisCodePage(pet.actor(), code));
                });
            } else {
                showCard(feedback, pet, found, filter);
            }
        }, pet.world());
    }

    private void showCard(Consumer<Message> feedback, Pet pet, Target found, Optional<GeneFilter> filter) {
        var access = found.access(pet.actor(), DisclosureAccess.Permission.READ_ANALYSIS);
        deliver(feedback, pet, found, repo -> repo.analysis(found.blueprint(), access)
                .thenApply(view -> filter.map(value -> value.apply(view)).orElse(view)), view -> {
            var candidate = found.candidate().snapshot().candidate();
            pet.storage().use(repo -> repo.loadPetName(candidate.candidateId())).whenCompleteAsync((stored, failure) -> {
                if (!valid(pet, found.ownership())) return;
                var name = failure == null ? stored.map(TamingRepository.StoredPetName::name).orElse("") : projection.petName(pet.target());
                var species = PetPresentation.speciesName(found.ownership().roleBinding().orElseThrow().controlled());
                var editor = new GeneCardPage.NameEditor(species, name, failure == null ? input -> rename(pet, found, input) : null);
                var page = new GeneCardPage(pet.actor(), view, candidate.genome().familyId(),
                        filter.isPresent() ? "server.genesis.scan.card.noMatch" : "server.genesis.scan.card.empty", editor);
                page.open(pet.actor().getReference(), pet.store(), pet.storage(), candidate.candidateId());
            }, pet.world());
        });
    }

    private CompletableFuture<TamingRepository.PetRename> rename(Pet pet, Target found, String name) {
        var owner = control.projectedPet(pet.target(), pet.store());
        if (owner == null || !owner.owner().equals(pet.actor().getUuid()) || !owner.version().equals(found.ownership().version())
                || storage.get() != pet.storage() || !pet.actor().hasPermission(PERMISSION, false)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Pet name ownership changed"));
        }
        var operation = UUID.randomUUID();
        return control.verifyPetOwner(owner, pet.target(), pet.store()).thenCompose(allowed -> allowed
                ? pet.storage().use(repo -> repo.renamePet(operation, pet.actor().getUuid(), found.ownership(), found.candidate(), name, Instant.now()))
                : CompletableFuture.failedFuture(new IllegalStateException("Pet name ownership unavailable")))
                .thenApplyAsync(result -> {
                    var target = pet.world().getEntityStore().getRefFromUUID(owner.npc().entityId());
                    result.name().ifPresent(saved -> {
                        projection.updatePetName(target, pet.store(), owner, saved);
                        if (result.changed() && saved.offended() && owner.equals(control.projectedPet(target, pet.store()))) {
                            PetPresentation.offended(pet.actor(), target, pet.store());
                        }
                    });
                    return result;
                }, pet.world());
    }

    private <T> void deliver(Consumer<Message> feedback, Pet pet, Target found,
                             Function<KnowledgeRepository, CompletableFuture<T>> read, Consumer<T> send) {
        pet.storage().useKnowledge(pet.configuration().knowledgeService(), read)
                .thenCompose(view -> pet.storage().use(repo -> repo.loadNpcControlState(pet.request().npc()))
                        .thenApply(current -> current.filter(found.ownership()::equals).map(ignored -> view)))
                .whenCompleteAsync((view, failure) -> {
                    if (failure != null || view.isEmpty() || !valid(pet, found.ownership())) {
                        report(feedback, "denied");
                        return;
                    }
                    send.accept(view.orElseThrow());
                }, pet.world());
    }

    private boolean canRead(Pet pet, Target found) {
        return valid(pet, found.ownership()) && found.candidate().snapshot().extensions().isEmpty();
    }

    private boolean valid(Pet pet, NpcControlState state) {
        var target = pet.target();
        var store = pet.store();
        var actor = pet.actor();
        var npc = pet.request().npc();
        if (storage.get() != pet.storage() || configuration.get() != pet.configuration()
                || HytaleContactAuthorization.inspectIdentity(pet.request(), actor, pet.world(), store).actor() != Gate.PASS
                || !PermissionsModule.get().hasPermission(actor.getUuid(), PERMISSION, false)
                || !target.isValid() || target.getStore() != store || !target.equals(pet.world().getEntityStore().getRefFromUUID(npc.entityId()))
                || !state.npc().equals(npc) || !state.roleInstalled()
                || state.claim().filter(claim -> claim.owner().equals(Optional.of(actor.getUuid()))
                        && claim.controller().equals(WildAdoptionPolicy.GENESIS_CONTROLLER)).isEmpty()
                || store.getComponent(target, DeathComponent.getComponentType()) != null
                || store.getComponent(actor.getReference(), DeathComponent.getComponentType()) != null
                || store.getComponent(target, DeployableComponent.getComponentType()) != null
                || !projection.hasAppliedOwner(target, state, actor.getUuid(), store)
                || control.roleCoverage(npc).filter(pet.external()::equals).isEmpty()) return false;
        var entity = store.getComponent(target, NPCComponent.getComponentType());
        if (entity == null || state.roleBinding().filter(binding -> binding.controlled().equals(entity.getRoleName())).isEmpty()) return false;
        if (pet.activePet() != null) return control.stillOwnsPet(actor, store, pet.activePet())
                && PetActions.inWheelRange(ReleasedWolfContact.distanceSquared(store, target, actor.getReference()));
        return ReleasedWolfContact.distance(store, target, actor.getReference()) <= pet.range()
                && TargetUtil.getTargetEntity(actor.getReference(), (float)pet.range(), store) == target;
    }

    private boolean isActive(Scan scan) { return active.get(scan.pet().actor().getUuid()) == scan; }

    private void finish(CommandContext context, Scan scan, String state) {
        if (active.remove(scan.pet().actor().getUuid(), scan)) report(context, state);
    }

    private static void report(CommandContext context, String state) {
        report(context::sendMessage, state);
    }

    private static void report(Consumer<Message> feedback, String state) {
        feedback.accept(Message.translation("server.genesis.scan." + state));
    }

    void close() { active.clear(); }
}
