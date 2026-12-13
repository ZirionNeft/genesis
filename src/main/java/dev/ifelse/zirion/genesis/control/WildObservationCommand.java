package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.knowledge.DisclosureAccess;
import dev.ifelse.zirion.genesis.core.knowledge.GeneFilter;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Gate;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Intent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Request;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.knowledge.KnowledgeRepository;
import dev.ifelse.zirion.genesis.persistence.taming.CandidateSnapshot;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredCandidate;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.Function;
import java.util.function.Consumer;

/** Opt-in observation creates a durable candidate and leaves all native components alone. */
final class WildObservationCommand extends AbstractPlayerCommand {
    static final String PERMISSION = "genesis.research.observe";
    private static final String SCAN_PERMISSION = "genesis.research.scan";
    private static final int NATIVE_ALERTED_RANGE = 18; // Shared by the qualified predator roles.
    private final NpcControlRuntime control;
    private final RetamingGameplay game;
    private final Supplier<StorageRuntime> storage;
    private final Supplier<ConfigurationRuntime.Snapshot> configuration;
    private final SecureRandom seeds = new SecureRandom();
    private final Map<UUID, Target> active = new ConcurrentHashMap<>();
    private record ProgressKey(UUID actor, NpcIdentity npc) {}
    private record SavedProgress(double fraction, long updatedNanos) {}
    private final Map<ProgressKey, SavedProgress> interrupted = new ConcurrentHashMap<>();
    private enum Action { OBSERVE, SCAN, CARD, FILTER, CODE, FAMILY }

    private record Target(PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target,
                          Request request, ObservableCanid canid, ConfigurationRuntime.Snapshot config,
                          StorageRuntime backend, Progress progress) {
        boolean research() { return progress == null; }
    }

    // Fraction is accumulated only while actively observing; elapsed wall time between attempts is excluded.
    static final class Progress {
        private long lastSample;
        private double fraction;
        private int reported;
        private List<String> clues = List.of();

        Progress(long started) {
            this.lastSample = started;
        }

        void resume(double saved, List<String> hints) {
            fraction = Math.max(0, Math.min(saved, .999999));
            reported = (int) Math.floor(fraction * 4);
            clues = List.copyOf(hints);
        }

        int update(long now, double distance, double maxRange, WildObservationPage.Cue cue) {
            double elapsed = Math.max(0, now - lastSample);
            double seconds = observationSeconds(distance, maxRange) * observationFactor(cue);
            fraction = Math.min(1, fraction + elapsed / TimeUnit.SECONDS.toNanos(1) / seconds);
            lastSample = now;
            int step = (int) Math.min(4, Math.floor(fraction * 4 + 1e-9));
            if (step <= reported) return 0;
            reported = step;
            return step * 25;
        }
    }

    static double observationSeconds(double distance, double maximumRange) {
        if (!Double.isFinite(distance) || !Double.isFinite(maximumRange)) return 12;
        double span = Math.max(1, maximumRange - 5);
        return 2 + 10 * Math.max(0, Math.min(1, (distance - 5) / span));
    }

    static double observationFactor(WildObservationPage.Cue cue) {
        return switch (cue) {
            case RESTING -> .75;
            case ALERT, SEARCHING, FLEEING, COMBAT -> 1.25;
            default -> 1;
        };
    }

    private static ProgressKey progressKey(Target target) {
        return new ProgressKey(target.actor().getUuid(), target.request().npc());
    }

    WildObservationCommand(NpcControlRuntime control, RetamingGameplay game, Supplier<StorageRuntime> storage,
                           Supplier<ConfigurationRuntime.Snapshot> configuration) {
        super("genesisobserve", "server.genesis.observe.description");
        this.control = control;
        this.game = game;
        this.storage = storage;
        this.configuration = configuration;
        requirePermission(PERMISSION);
        addSubCommand(new ResearchCommand("scan", Action.SCAN));
        addSubCommand(new ResearchCommand("card", Action.CARD));
        addSubCommand(new ResearchCommand("filter", Action.FILTER));
        addSubCommand(new ResearchCommand("code", Action.CODE));
        addSubCommand(new ResearchCommand("family", Action.FAMILY));
    }

    @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player,
                                     PlayerRef actor, World world) {
        observe(context::sendMessage, store, player, actor, world);
    }

    private final class ResearchCommand extends AbstractPlayerCommand {
        private final Action action;
        private final RequiredArg<String> gene;

        ResearchCommand(String name, Action action) {
            super(name, "server.genesis.observe." + name + "Description");
            this.action = action;
            this.gene = action == Action.FILTER
                    ? withRequiredArg("gene", "server.genesis.scan.filterArgument", ArgTypes.STRING) : null;
            requirePermission(SCAN_PERMISSION);
        }

        @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player,
                                         PlayerRef actor, World world) {
            Optional<GeneFilter> filter;
            try {
                filter = gene == null ? Optional.empty() : Optional.of(GeneFilter.parse(gene.get(context)));
            } catch (IllegalArgumentException invalid) {
                report(context::sendMessage, "invalidFilter");
                return;
            }
            start(context::sendMessage, store, player, actor, world, action, filter);
        }
    }

    void observe(Consumer<Message> feedback, Store<EntityStore> store, Ref<EntityStore> player, PlayerRef actor, World world) {
        var taming = game.activeContact(actor, world);
        if (taming != null) {
            active.computeIfPresent(actor.getUuid(), (ignored, observation) -> observation.research() ? observation : null);
            openTamingCard(feedback, store, player, actor, taming);
            return;
        }
        start(feedback, store, player, actor, world, Action.OBSERVE, Optional.empty());
    }

    float observationRange() {
        var config = configuration.get();
        return config == null ? 0 : range(config, false);
    }

    private static void openTamingCard(Consumer<Message> feedback, Store<EntityStore> store, Ref<EntityStore> player,
                                       PlayerRef actor, RetamingGameplay.ActiveContact contact) {
        var snapshot = contact.snapshot();
        if (snapshot == null) {
            report(feedback, "contactPending");
            return;
        }
        var target = contact.target();
        var npc = store.getComponent(target, NPCComponent.getComponentType());
        var catalog = NpcTamingCatalog.bundled();
        var binding = npc == null ? null : catalog.forSource(npc.getRoleName());
        if (binding == null && npc != null) binding = catalog.forControlled(npc.getRoleName());
        if (binding == null) {
            report(feedback, "denied");
            return;
        }
        var canid = binding.observation();
        var page = new WildObservationPage(actor, target, canid, snapshot.state().context().family(),
                recognizable(store, target, canid), WildObservationPage.Cue.UNKNOWN, snapshot);
        page.open(player, store, contact.backend(), snapshot.candidateId());
    }

    private void start(Consumer<Message> feedback, Store<EntityStore> store, Ref<EntityStore> player,
                       PlayerRef actor, World world, Action action, Optional<GeneFilter> filter) {
        boolean research = action != Action.OBSERVE;
        var config = configuration.get();
        var backend = storage.get();
        if (config == null || backend == null || backend.state() != StorageRuntime.State.READY) {
            report(feedback, "unavailable");
            return;
        }
        float distance = range(config, research);
        var target = TargetUtil.getTargetEntity(player, distance, store);
        if (target == null || !target.isValid()) {
            if (research) {
                report(feedback, "denied");
            } else {
                feedback.accept(Message.translation("server.genesis.observe.noTarget"));
            }
            return;
        }
        var entity = store.getComponent(target, NPCComponent.getComponentType());
        var binding = entity == null ? null : NpcTamingCatalog.bundled().forSource(entity.getRoleName());
        if (binding == null) {
            report(feedback, "unsupportedTarget");
            return;
        }
        var id = store.getComponent(target, UUIDComponent.getComponentType());
        if (id == null) {
            report(feedback, "wildUnverified");
            return;
        }
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), id.getUuid());
        var request = new Request(UUID.randomUUID(), actor.getUuid(), npc, Intent.OBSERVE);
        var progress = research ? null : new Progress(System.nanoTime());
        var selection = new Target(actor, world, store, target, request, binding.observation(), config, backend, progress);
        if (!eligibleWild(selection)) {
            report(feedback, "wildUnverified");
            return;
        }
        if (!valid(selection)) {
            report(feedback, "denied");
            return;
        }
        if (!research) {
            var marked = store.getComponent(target, MarkedEntitySupport.getComponentType());
            if (marked == null) {
                report(feedback, "denied");
                return;
            }
            if (!unnoticed(cue(selection), player, marked::getMarkedEntityRef)) {
                report(feedback, "noticed");
                return;
            }
        }
        if (active.putIfAbsent(actor.getUuid(), selection) != null) {
            report(feedback, "busy");
            return;
        }
        if (!research) {
            report(feedback, "started");
            progress.lastSample = System.nanoTime();
            var saved = interrupted.remove(progressKey(selection));
            var clues = new ArrayList<>(List.of("species", "traits", "behaviour"));
            Collections.shuffle(clues);
            progress.resume(saved == null ? 0 : saved.fraction(), clues);
            tick(feedback, selection);
            return;
        }
        prepareResearch(feedback, selection, action, filter);
    }

    private static float range(ConfigurationRuntime.Snapshot config, boolean research) {
        var rules = config.catalogs().gameplayRules();
        return research ? rules.taming().contactRange().floatValue() : wildRange(rules);
    }

    static float wildRange(GameplayRules rules) {
        return Math.max(rules.observation().rangeBlocks(), NATIVE_ALERTED_RANGE + rules.taming().contactRange().floatValue());
    }

    private void tick(Consumer<Message> feedback, Target target) {
        if (!current(target)) return;
        var progress = target.progress();
        if (!valid(target)) {
            interrupt(feedback, target);
            return;
        }
        double distance = ReleasedWolfContact.distance(target.store(), target.target(), target.actor().getReference());
        int percent = progress.update(System.nanoTime(), distance, wildRange(target.config().catalogs().gameplayRules()),
                cue(target));
        if (percent > 0 && percent < 100) {
            String clue = progress.clues.get(percent / 25 - 1);
            var model = target.store().getComponent(target.target(), ModelComponent.getComponentType());
            boolean recognizable = model != null && model.getModel() != null
                    && target.canid().role().equals(model.getModel().getModelAssetId())
                    && (target.canid().texture() == null || target.canid().texture().equals(model.getModel().getTexture()));
            String value = switch (clue) {
                case "species" -> target.canid().cardKey();
                case "traits" -> recognizable ? target.canid().traitsKey() : "unknownTraits";
                default -> "cue." + cue(target).key;
            };
            feedback.accept(Message.translation("server.genesis.observe.clue." + clue)
                    .param("value", Message.translation("server.genesis.observe.card." + value)));
        }
        if (percent < 100) {
            try {
                control.scheduleOnWorld(target.world(), () -> tick(feedback, target), 250, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                finish(feedback, target, "interrupted");
            }
            return;
        }

        completeObservation(feedback, target);
    }

    private void completeObservation(Consumer<Message> feedback, Target target) {
        var request = target.request();
        var backend = target.backend();
        backend.use(repo -> repo.loadNpcControlState(request.npc()).thenApply(Optional::isEmpty))
                .whenCompleteAsync((eligible, failure) -> {
                    if (!current(target)) return;
                    if (failure != null || !eligible || !valid(target)) {
                        interrupt(feedback, target);
                        return;
                    }
                    backend.use(repo -> repo.observe(request.operationId(), request.actorId(), request.npc(),
                            target.canid().founder(), () -> proposal(target)))
                            .whenCompleteAsync((saved, rejected) -> {
                                if (control.observationTargetDied(request.npc(), target.target())) {
                                    finish(feedback, target, "interrupted");
                                    return;
                                }
                                if (!current(target)) return;
                                if (!valid(target)) {
                                    interrupt(feedback, target);
                                    return;
                                }
                                if (rejected != null || !saved.snapshot().extensions().isEmpty()) {
                                    finish(feedback, target, "denied");
                                    return;
                                }
                                if (!active.remove(request.actorId(), target)) return;
                                control.rememberWildObservation(backend, target.target(), request.actorId());
                                report(feedback, "complete");
                                 openCard(target, saved);
                            }, target.world());
                }, target.world());
    }

    private CompletableFuture<Optional<StoredCandidate>> researchCandidate(Target target) {
        var npc = target.request().npc();
        return target.backend().use(repo -> repo.findCandidate(npc).thenCombine(repo.loadNpcControlState(npc),
                (candidate, control) -> control.isEmpty() ? candidate : Optional.<StoredCandidate>empty())
                .thenCompose(candidate -> {
                    if (candidate.isEmpty()) return CompletableFuture.completedFuture(candidate);
                    var saved = candidate.orElseThrow().snapshot();
                    if (!saved.extensions().isEmpty() || !target.canid().founder().equals(saved.candidate().founder()))
                        return CompletableFuture.completedFuture(Optional.empty());
                    return repo.hasObserved(target.actor().getUuid(), saved.candidate().candidateId())
                            .thenApply(observed -> observed ? candidate : Optional.empty());
                }));
    }

    private void prepareResearch(Consumer<Message> feedback, Target target, Action action, Optional<GeneFilter> filter) {
        researchCandidate(target).whenCompleteAsync((found, failure) -> {
            if (!current(target)) return;
            if (failure != null || found.isEmpty() || !valid(target)) {
                finish(feedback, target, "observeFirst");
                return;
            }
            var candidate = found.orElseThrow();
            if (action != Action.SCAN) {
                switch (action) {
                    case CARD, FILTER -> showAnalysis(feedback, target, candidate, filter);
                    case CODE -> {
                        var access = access(target, candidate, DisclosureAccess.Permission.READ_FULL_CODE);
                        deliver(feedback, target, candidate, repo -> repo.fullCode(blueprint(candidate), access), code -> {
                            var ref = target.actor().getReference();
                            var player = target.store().getComponent(ref, Player.getComponentType());
                            if (player != null) player.getPageManager().openCustomPage(ref, target.store(),
                                    new GenesisCodePage(target.actor(), code));
                        });
                    }
                    case FAMILY -> deliver(feedback, target, candidate, repo -> repo.wildProfiles(target.actor().getUuid(),
                            candidate.snapshot().candidate().genome().familyId()), count -> target.actor().sendMessage(
                                    Message.translation("server.genesis.observe.familyProgress").param("count", count)));
                    default -> throw new IllegalStateException("Unexpected research action");
                }
                return;
            }
            target.backend().useKnowledge(target.config().knowledgeService(),
                    repo -> repo.nextScanStart(target.actor().getUuid())).whenCompleteAsync((deadline, error) -> {
                if (!current(target)) return;
                if (error != null || !valid(target)) {
                    finish(feedback, target, "interrupted");
                    return;
                }
                var startedAt = Instant.now();
                if (startedAt.isBefore(deadline)) {
                    finish(feedback, target, "scanCooldown");
                    return;
                }
                report(feedback, "scanStarted");
                scanTick(feedback, target, candidate, startedAt, System.nanoTime());
            }, target.world());
        }, target.world());
    }

    private void scanTick(Consumer<Message> feedback, Target target, StoredCandidate candidate, Instant started, long monotonicStart) {
        if (!current(target)) return;
        if (!valid(target)) {
            finish(feedback, target, "interrupted");
            return;
        }
        var duration = target.config().catalogs().gameplayRules().geneticScan().duration();
        if (System.nanoTime() - monotonicStart < duration.toNanos()) {
            try {
                control.scheduleOnWorld(target.world(), () -> scanTick(feedback, target, candidate, started, monotonicStart),
                        250, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                finish(feedback, target, "interrupted");
            }
            return;
        }

        researchCandidate(target).whenCompleteAsync((found, error) -> {
            if (!current(target)) return;
            if (error != null || !sameVersion(found, candidate) || !valid(target)) {
                finish(feedback, target, "interrupted");
                return;
            }
            var access = access(target, candidate, DisclosureAccess.Permission.RECORD_ANALYSIS);
            var completed = Instant.now();
            target.backend().useKnowledge(target.config().knowledgeService(), repo -> repo.completeScan(
                    target.request().operationId(), blueprint(candidate), access, started, completed,
                    TamingRepository.wildScanPrecondition(candidate))).whenCompleteAsync((revision, failure) -> {
                if (!current(target)) return;
                if (failure != null || !valid(target)) {
                    finish(feedback, target, "interrupted");
                } else {
                    showAnalysis(feedback, target, candidate, Optional.empty());
                }
            }, target.world());
        }, target.world());
    }

    private void showAnalysis(Consumer<Message> feedback, Target target, StoredCandidate candidate, Optional<GeneFilter> filter) {
        var access = access(target, candidate, DisclosureAccess.Permission.READ_ANALYSIS);
        deliver(feedback, target, candidate, repo -> repo.analysis(blueprint(candidate), access)
                .thenApply(view -> filter.map(value -> value.apply(view)).orElse(view)), view -> {
            var actor = target.actor();
            var record = candidate.snapshot().candidate();
            var page = new GeneCardPage(actor, view, record.genome().familyId(),
                    filter.isPresent() ? "server.genesis.scan.card.noMatch" : "server.genesis.observe.scanEmpty");
            page.open(actor.getReference(), target.store(), target.backend(), record.candidateId());
        });
    }

    private <T> void deliver(Consumer<Message> feedback, Target target, StoredCandidate candidate,
                             Function<KnowledgeRepository, CompletableFuture<T>> read, Consumer<T> send) {
        target.backend().useKnowledge(target.config().knowledgeService(), read)
                .thenCompose(view -> researchCandidate(target).thenApply(found ->
                        sameVersion(found, candidate) ? Optional.of(view) : Optional.<T>empty()))
                .whenCompleteAsync((view, failure) -> {
                    if (!active.remove(target.actor().getUuid(), target)) return;
                    if (failure != null || view.isEmpty() || !valid(target)) {
                        report(feedback, "denied");
                        return;
                    }
                    send.accept(view.orElseThrow());
                }, target.world());
    }

    private static boolean sameVersion(Optional<StoredCandidate> current, StoredCandidate baseline) {
        return current.filter(found -> found.version().equals(baseline.version()) &&
                found.snapshot().candidate().candidateId().equals(baseline.snapshot().candidate().candidateId())).isPresent();
    }

    private static DisclosureAccess access(Target target, StoredCandidate saved, DisclosureAccess.Permission permission) {
        var subject = new KnowledgeSubject(KnowledgeSubject.Kind.WILD_CANDIDATE, saved.snapshot().candidate().candidateId());
        return new DisclosureAccess(target.actor().getUuid(), subject, saved.version().revision(), Set.of(permission));
    }

    private static GenesisBlueprint blueprint(StoredCandidate saved) {
        var candidate = saved.snapshot().candidate();
        return new GenesisBlueprint(candidate.replay().context().catalogs().expressionRules().references(),
                candidate.form().historicalForm(), candidate.genome(), candidate.replay().request().seed(), List.of());
    }

    private boolean current(Target target) {
        return active.get(target.actor().getUuid()) == target;
    }

    /** The visual follows unfinished progress, independently of the player's aim. */
    boolean showProgress(UUID actor, UUID world, Ref<EntityStore> target, Store<EntityStore> store) {
        var entity = store.getComponent(target, NPCComponent.getComponentType());
        if (entity == null || NpcTamingCatalog.bundled().forSource(entity.getRoleName()) == null) return false;
        var id = store.getComponent(target, UUIDComponent.getComponentType());
        if (id == null) return false;
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world, id.getUuid());
        var observation = active.get(actor);
        boolean inProgress = observation != null && observation.target() == target
                && observation.progress() != null && observation.progress().fraction > 0;
        return (inProgress || interrupted.containsKey(new ProgressKey(actor, npc)))
                && store.getComponent(target, DeathComponent.getComponentType()) == null
                && control.qualifiedWildRole(npc, target, entity, store);
    }

    private static void openCard(Target observation, StoredCandidate saved) {
        var store = observation.store();
        var actor = observation.actor();
        var candidate = saved.snapshot().candidate();
        var canid = observation.canid();
        var page = new WildObservationPage(actor, observation.target(), canid, candidate.genome().familyId(),
                recognizable(store, observation.target(), canid), cue(observation), null);
        page.open(actor.getReference(), store, observation.backend(), candidate.candidateId());
    }

    private static boolean recognizable(Store<EntityStore> store, Ref<EntityStore> target, ObservableCanid canid) {
        var component = store.getComponent(target, ModelComponent.getComponentType());
        var model = component == null ? null : component.getModel();
        return model != null && canid.role().equals(model.getModelAssetId())
                && (canid.texture() == null || canid.texture().equals(model.getTexture()));
    }

    private CandidateSnapshot proposal(Target observation) {
        var config = observation.config();
        var npc = observation.request().npc();
        var policy = observation.canid().distribution(config.catalogs());
        var generator = new WildGenomeGenerator(config.wildContext(policy));
        var request = new WildGenomeGenerator.Request(npc, UUID.randomUUID(), observation.canid().founder(),
                observation.canid().affinity(npc), seeds.nextLong());
        return new CandidateSnapshot(generator.observe(request, Optional.empty()), Map.of());
    }

    private boolean valid(Target observation) {
        var actor = observation.actor();
        var store = observation.store();
        var target = observation.target();
        var request = observation.request();
        float range = range(observation.config(), observation.research());
        return storage.get() == observation.backend() && configuration.get() == observation.config()
                && HytaleContactAuthorization.inspectIdentity(request, actor, observation.world(), store).actor() == Gate.PASS
                && PermissionsModule.get().hasPermission(actor.getUuid(), PERMISSION, false)
                && (!observation.research() || PermissionsModule.get().hasPermission(actor.getUuid(), SCAN_PERMISSION, false))
                && store.getComponent(actor.getReference(), DeathComponent.getComponentType()) == null
                && target.equals(observation.world().getEntityStore().getRefFromUUID(request.npc().entityId()))
                && eligibleWild(observation)
                && eligibleForObservation(observation)
                && ReleasedWolfContact.distance(store, target, actor.getReference()) <= range
                && target.equals(TargetUtil.getTargetEntity(actor.getReference(), range, store));
    }

    private static WildObservationPage.Cue cue(Target target) {
        var state = target.store().getComponent(target.target(), StateSupport.getComponentType());
        return WildObservationPage.Cue.fromNativeState(state == null ? null : state.getStateName());
    }

    static boolean eligible(WildObservationPage.Cue cue) {
        return cue != WildObservationPage.Cue.COMBAT && cue != WildObservationPage.Cue.UNKNOWN;
    }

    private static boolean eligibleForObservation(Target observation) {
        var cue = cue(observation);
        if (cue == WildObservationPage.Cue.UNKNOWN) return false;
        if (observation.research()) return eligible(cue);
        var marked = observation.store().getComponent(observation.target(), MarkedEntitySupport.getComponentType());
        if (marked == null) return false;
        var locked = marked.getMarkedEntityRef(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
        if (locked != null && (!locked.isValid() || locked.getStore() != observation.store())) return false;
        return observationTargetAllowed(cue, locked != null,
                locked != null && locked.equals(observation.actor().getReference()));
    }

    static boolean observationTargetAllowed(WildObservationPage.Cue cue, boolean hasTarget, boolean targetsObserver) {
        if (cue == WildObservationPage.Cue.UNKNOWN || targetsObserver) return false;
        return cue != WildObservationPage.Cue.COMBAT || hasTarget;
    }

    static boolean unnoticed(WildObservationPage.Cue cue, Ref<EntityStore> observer,
                             Function<String, Ref<EntityStore>> marked) {
        var target = marked.apply(MarkedEntitySupport.DEFAULT_TARGET_SLOT);
        if (target != null) return !observer.equals(target);
        return cue != WildObservationPage.Cue.ALERT && cue != WildObservationPage.Cue.SEARCHING
                && cue != WildObservationPage.Cue.FLEEING;
    }

    private boolean eligibleWild(Target observation) {
        var target = observation.target();
        var store = observation.store();
        if (!target.isValid() || store.getComponent(target, DeathComponent.getComponentType()) != null) return false;
        var npc = store.getComponent(target, NPCComponent.getComponentType());
        return npc != null && observation.canid().role().equals(npc.getRoleName())
                && control.qualifiedWildRole(observation.request().npc(), target, npc, store);
    }

    private void interrupt(Consumer<Message> feedback, Target observation) {
        if (!active.remove(observation.actor().getUuid(), observation)) return;
        double fraction = observation.progress().fraction;
        if (fraction > 0) {
            if (interrupted.size() >= 4096) interrupted.entrySet().stream()
                    .min(Map.Entry.comparingByValue((a, b) -> Long.compare(a.updatedNanos(), b.updatedNanos())))
                    .ifPresent(entry -> interrupted.remove(entry.getKey(), entry.getValue()));
            interrupted.put(progressKey(observation), new SavedProgress(fraction, System.nanoTime()));
        }
        report(feedback, "interrupted");
    }

    private void finish(Consumer<Message> feedback, Target observation, String result) {
        if (active.remove(observation.actor().getUuid(), observation)) report(feedback, result);
    }

    private static void report(Consumer<Message> feedback, String result) {
        feedback.accept(Message.translation("server.genesis.observe." + result));
    }

    void close() { active.clear(); interrupted.clear(); }
}
