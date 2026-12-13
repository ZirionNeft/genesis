package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.math.shape.Box;
import com.hypixel.hytale.protocol.SoundCategory;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.BoundingBox;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.SoundUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Intent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Gate;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Request;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.Band;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.RetamingRules;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.StoredSession;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.PreparedFood;
import dev.ifelse.zirion.genesis.persistence.taming.TamingSessionSnapshot;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

final class RetamingGameplay {
    private static final Duration ADMISSION_BUDGET = Duration.ofSeconds(2);
    private final NpcControlRuntime control;
    private final ReleasedWolfContact contact;
    private final Supplier<StorageRuntime> storage;
    private final HytaleLogger logger;
    private final Clock clock;
    private final Map<UUID, Attempt> attempts = new ConcurrentHashMap<>();

    private static final class Attempt {
        final Request request;
        final PlayerRef actor;
        final World world;
        final Store<EntityStore> store;
        final Ref<EntityStore> target;
        final StorageRuntime backend;
        final boolean wild;
        StoredSession saved;
        boolean busy = true;
        boolean ended;
        boolean ownsFocus;
        boolean releasing;
        boolean attacked;
        boolean adopted;
        boolean foodUnsettled;

        Attempt(Request request, PlayerRef actor, World world, Store<EntityStore> store, Ref<EntityStore> target, StorageRuntime backend,
                boolean wild) {
            this.request = request;
            this.actor = actor;
            this.world = world;
            this.store = store;
            this.target = target;
            this.backend = backend;
            this.wild = wild;
        }
    }

    RetamingGameplay(NpcControlRuntime control, ReleasedWolfContact contact, Supplier<StorageRuntime> storage, HytaleLogger logger) {
        this(control, contact, storage, logger, Clock.systemUTC());
    }

    RetamingGameplay(NpcControlRuntime control, ReleasedWolfContact contact, Supplier<StorageRuntime> storage,
                     HytaleLogger logger, Clock clock) {
        this.control = control;
        this.contact = contact;
        this.storage = storage;
        this.logger = logger;
        this.clock = java.util.Objects.requireNonNull(clock);
    }

    CompletableFuture<String> start(PlayerRef actor, World world, Store<EntityStore> store) {
        return start(actor, world, store, false);
    }

    CompletableFuture<String> start(PlayerRef actor, World world, Store<EntityStore> store, boolean wild) {
        double range = control.contactRange();
        var target = range > 0 ? TargetUtil.getTargetEntity(actor.getReference(), (float) range, store) : null;
        return start(actor, world, store, wild, target, range);
    }

    private CompletableFuture<String> start(PlayerRef actor, World world, Store<EntityStore> store, boolean wild,
                                            Ref<EntityStore> target, double range) {
        if (target == null || !target.isValid()) return result("NO_TARGET");
        if (wild && !control.hasFreshWildObservation(target, actor.getUuid())) return result("OBSERVE_FIRST");
        if (wild && !NpcControlRuntime.supportsWildRoleStorage(world)) return result("WILD_ROLE_STORAGE_UNAVAILABLE");
        var uuid = store.getComponent(target, UUIDComponent.getComponentType());
        var backend = storage.get();
        if (uuid == null || backend == null || backend.state() != StorageRuntime.State.READY) return result("TARGET_OR_STORAGE_UNAVAILABLE");
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid());
        var request = new Request(UUID.randomUUID(), actor.getUuid(), npc, Intent.ADOPT);
        var attempt = new Attempt(request, actor, world, store, target, backend, wild);
        if (attempts.putIfAbsent(actor.getUuid(), attempt) != null) return result("CONTACT_ALREADY_OPEN");
        return recoverFood(attempt).thenComposeAsync(ignored -> prepare(attempt), world).thenCompose(permit -> {
            if (attempt.ended) return result("CONTACT_ENDED");
            if (wild) return startWild(attempt, permit, range);
            var state = permit.state();
            var prior = state.session();
            var outcome = prior.snapshot().state().outcome();
            boolean attach = state.currentAttempt() && (outcome == TamingResolver.Outcome.ACTIVE || outcome == TamingResolver.Outcome.SUCCEEDED);
            if (attach && !actor.getUuid().equals(prior.snapshot().actorId())) return result("ATTEMPT_RESERVED");
            if (!attach && !prior.snapshot().canStartRetaming(clock.instant())) return result("TIRED " + retryStatus(prior));
            var liveRules = contactRules(control.rulesFor(permit), permit.binding().releasedRounds());
            boolean retainedRetry = outcome == TamingResolver.Outcome.INTERRUPTED && actor.getUuid().equals(prior.snapshot().actorId());
            var rules = attach || retainedRetry ? prior.snapshot().state().context().policy() : liveRules.policy();
            if (rules.minigameEnabled() && rules.reactionTimerEnabled()) return result("UNSUPPORTED_TAMING_MODE");
            if (!contact.startGameplay(npc, world, store, target, actor, range,
                    () -> control.watchGame(request, actor, world, store, backend, permit),
                    reason -> {
                        attempt.attacked = ReleasedWolfContact.ATTACKED.equals(reason);
                        ended(attempt);
                    })) return result("CONTACT_UNAVAILABLE");
            attempt.ownsFocus = true;
            var begin = attach ? backend.use(repo -> repo.attachRetaming(prior, npc, state.control().version(), actor.getUuid()))
                    : backend.use(repo -> repo.beginRetaming(request.operationId(), actor.getUuid(), npc,
                            UUID.randomUUID(), state.control().version(), clock.instant(), liveRules));
            return begin.thenComposeAsync(saved -> {
                attempt.saved = saved;
                if (attempt.ended) return result("CONTACT_ENDED");
                return saved.snapshot().state().outcome() == TamingResolver.Outcome.SUCCEEDED
                        ? adopt(attempt) : result(status(saved));
            }, world);
        }).whenCompleteAsync((message, failure) -> {
            if (failure != null || attempt.saved == null) close(attempt);
            settled(attempt);
        }, world);
    }

    private CompletableFuture<String> startWild(Attempt attempt, NpcControlRuntime.GameAdmission permit, double range) {
        var actor = attempt.actor;
        // The asynchronous admission may finish after the observation has expired or the NPC has unloaded.
        if (!control.hasFreshWildObservation(attempt.target, actor.getUuid())) return result("OBSERVE_FIRST");
        var request = attempt.request;
        var state = permit.state();
        var previous = state.session();
        var config = control.admittedConfiguration(permit);
        boolean attach = previous != null && previous.snapshot().retryAt().isEmpty();
        boolean retainedRetry = previous != null && previous.snapshot().state().outcome() == TamingResolver.Outcome.INTERRUPTED
                && actor.getUuid().equals(previous.snapshot().actorId());
        int rounds = permit.binding().wildRounds();
        var speciesPolicy = config.config().taming().withContactRounds(rounds);
        var rules = attach || retainedRetry ? previous.snapshot().state().context().policy() : speciesPolicy;
        if (rules.minigameEnabled() && rules.reactionTimerEnabled()) return result("UNSUPPORTED_TAMING_MODE");
        if (attach && !previous.snapshot().actorId().equals(actor.getUuid()))
            return challenge(attempt, permit, previous, range);
        if (!attach && previous != null && !previous.snapshot().canStartRetaming(clock.instant())) return result("TIRED " + retryStatus(previous));
        if (!startWildFocus(attempt, permit, range)) return result("CONTACT_UNAVAILABLE");
        var liveRules = attach || previous == null ? null : contactRules(control.rulesFor(permit), rounds);
        var begin = attempt.backend.use(repo -> {
            if (attach) return repo.attachWild(request.npc(), actor.getUuid(), previous);
            if (previous != null) return repo.retryWild(request.operationId(), request.npc(), actor.getUuid(),
                    UUID.randomUUID(), previous, clock.instant(), liveRules);
            var candidate = state.candidate().snapshot().candidate();
            var original = config.tamingResolver(candidate.genome(), candidate.candidateId().toString()).context();
            var resolver = new TamingResolver(new TamingResolver.Context(original.configRevision(), original.algorithm(),
                    original.rulesReference(), original.rulesSha256(), speciesPolicy, original.rules(), original.family(),
                    original.contactSeed(), original.fearGainScale()));
            return repo.begin(request.operationId(), TamingSessionSnapshot.start(UUID.randomUUID(), candidate.candidateId(),
                    actor.getUuid(), resolver, clock.instant()));
        });
        return begin.thenComposeAsync(saved -> {
            attempt.saved = saved;
            if (attempt.ended) return result("CONTACT_ENDED");
            return saved.snapshot().state().outcome() == TamingResolver.Outcome.SUCCEEDED ? adopt(attempt) : result(status(saved));
        }, attempt.world);
    }

    private static RetamingRules contactRules(RetamingRules rules, int rounds) {
        return new RetamingRules(rules.revision(),
                rules.policy().withContactRounds(rounds), rules.previous(), rules.previousVersion());
    }

    private boolean startWildFocus(Attempt attempt, NpcControlRuntime.GameAdmission permit, double range) {
        attempt.ownsFocus = contact.startWild(attempt.request.npc(), attempt.world, attempt.store, attempt.target, attempt.actor,
                range, () -> control.watchGame(attempt.request, attempt.actor, attempt.world, attempt.store, attempt.backend, permit),
                reason -> {
                    attempt.attacked = ReleasedWolfContact.ATTACKED.equals(reason);
                    ended(attempt);
                });
        return attempt.ownsFocus;
    }

    /** Any player input that carries a taming action: an emote wheel entry, or the native use key with food in hand. */
    CompletableFuture<String> actionFromInput(PlayerRef actor, World world, Store<EntityStore> store, ActionId action) {
        return actionFromInput(actor, world, store, action, null);
    }

    CompletableFuture<String> actionFromInput(PlayerRef actor, World world, Store<EntityStore> store, ActionId action,
                                               Ref<EntityStore> target) {
        if (action == ActionId.GENTLE_TOUCH && !PetAnimations.canPetSafely(actor.getReference(), store)) {
            return result("CONTACT_UNAVAILABLE");
        }
        var facing = PetAnimations.captureFacing(actor.getReference(), store);
        var existing = find(actor, world);
        if (target != null && existing != null && existing.target != target) return result("NO_TARGET");
        if (existing != null && !existing.ended) return emoteMove(existing, action, facing);
        var starting = target == null ? start(actor, world, store, true)
                : start(actor, world, store, true, target, control.contactRange());
        return starting.thenCompose(message -> {
            if (!message.startsWith("TURN ")) return result(message);
            var started = find(actor, world);
            return started == null || started.ended ? result("CONTACT_ENDED") : emoteMove(started, action, facing);
        });
    }

    private CompletableFuture<String> emoteMove(Attempt attempt, ActionId action, Direction facing) {
        if (attempt.busy || attempt.saved == null) return result("ACTION_PENDING");
        var state = attempt.saved.snapshot().state();
        return state.context().policy().minigameEnabled()
                ? action(attempt.actor, attempt.world, action, state.turns(), facing) : auto(attempt.actor, attempt.world, facing);
    }

    private CompletableFuture<String> challenge(Attempt newcomer, NpcControlRuntime.GameAdmission permit,
                                                 StoredSession previous, double range) {
        var incumbent = attempts.get(previous.snapshot().actorId());
        if (incumbent == null || !incumbent.wild || incumbent.world != newcomer.world || incumbent.target != newcomer.target
                || incumbent.ended || incumbent.busy || !previous.equals(incumbent.saved)
                || previous.snapshot().state().outcome() != TamingResolver.Outcome.ACTIVE
                || !contact.active(newcomer.request.npc(), incumbent.actor)
                || !ReleasedWolfContact.canTarget(newcomer.store, newcomer.target, newcomer.actor.getReference(), range))
            return result("ATTEMPT_RESERVED");
        var npc = newcomer.store.getComponent(newcomer.target, NPCComponent.getComponentType());
        int offered = control.foodSuitability(newcomer.store, newcomer.actor.getReference(), npc);
        if (offered <= control.foodSuitability(newcomer.store, incumbent.actor.getReference(), npc))
            return result("ATTEMPT_RESERVED");

        incumbent.busy = true;
        return newcomer.backend.use(repo -> repo.transferWild(newcomer.request.operationId(), newcomer.request.npc(),
                newcomer.actor.getUuid(), UUID.randomUUID(), previous, clock.instant())).thenApplyAsync(saved -> {
            // Neither the player nor the selected stack was locked while the ledger committed.
            boolean stillEligible = !newcomer.ended && !incumbent.ended
                    && contact.active(newcomer.request.npc(), incumbent.actor)
                    && ReleasedWolfContact.canTarget(newcomer.store, newcomer.target, newcomer.actor.getReference(), range)
                    && control.foodSuitability(newcomer.store, newcomer.actor.getReference(), npc)
                        > control.foodSuitability(newcomer.store, incumbent.actor.getReference(), npc);
            // The old session is already interrupted in the same commit that moved the slot.
            incumbent.saved = null;
            close(incumbent);
            newcomer.saved = saved;
            if (!stillEligible || !startWildFocus(newcomer, permit, range)) {
                close(newcomer);
                return "CONTACT_ENDED";
            }
            return status(saved);
        }, newcomer.world).whenCompleteAsync((ignored, failure) -> settled(incumbent), newcomer.world);
    }

    CompletableFuture<String> action(PlayerRef actor, World world, ActionId action, Integer expectedTurn) {
        return action(actor, world, action, expectedTurn, null);
    }

    private CompletableFuture<String> action(PlayerRef actor, World world, ActionId action, Integer expectedTurn, Direction facing) {
        var attempt = find(actor, world);
        if (attempt == null || attempt.ended) return result("NO_CONTACT");
        if (attempt.busy) return result("ACTION_PENDING");
        if (!attempt.saved.snapshot().state().context().policy().minigameEnabled()) return result("USE_AUTO");
        int currentTurn = attempt.saved.snapshot().state().turns();
        if (expectedTurn != null && currentTurn != expectedTurn) return result(status(attempt.saved));
        attempt.busy = true;
        return settleAfter(attempt, advance(attempt, action, currentTurn, facing));
    }

    CompletableFuture<String> auto(PlayerRef actor, World world) {
        return auto(actor, world, null);
    }

    private CompletableFuture<String> auto(PlayerRef actor, World world, Direction facing) {
        var attempt = find(actor, world);
        if (attempt == null || attempt.ended) return result("NO_CONTACT");
        if (attempt.busy) return result("ACTION_PENDING");
        if (attempt.saved.snapshot().state().context().policy().minigameEnabled()) return result("AUTO_NOT_AVAILABLE");
        attempt.busy = true;
        return settleAfter(attempt, automatic(attempt, facing));
    }

    private CompletableFuture<String> automatic(Attempt attempt, Direction facing) {
        int turn = attempt.saved.snapshot().state().turns();
        return advance(attempt, null, turn, facing).thenComposeAsync(message -> {
            var state = attempt.saved.snapshot().state();
            return !attempt.ended && state.outcome() == TamingResolver.Outcome.ACTIVE && state.turns() > turn
                    ? automatic(attempt, null) : result(message);
        }, attempt.world);
    }

    private CompletableFuture<String> advance(Attempt attempt, ActionId action, int expectedTurn, Direction initialFacing) {
        var actor = attempt.actor;
        var world = attempt.world;
        var facing = initialFacing != null ? initialFacing : PetAnimations.captureFacing(actor.getReference(), attempt.store);
        return prepare(attempt).thenCompose(permit -> {
            if (attempt.ended || !contact.active(attempt.request.npc(), actor)) return result("CONTACT_ENDED");
            if (!permit.state().currentAttempt() || !permit.state().session().equals(attempt.saved)) return result("SESSION_CHANGED");
            var saved = attempt.saved;
            var before = saved.snapshot();
            var state = before.state();
            var resolver = new TamingResolver(state.context());
            var player = actor.getReference();
            if (action == ActionId.GENTLE_TOUCH && !PetAnimations.canPetSafely(player, attempt.store)) {
                return result("CONTACT_UNAVAILABLE");
            }
            double distance = ReleasedWolfContact.distance(attempt.store, attempt.target, player);
            if (!Double.isFinite(distance)) return result("CONTACT_UNAVAILABLE");
            var touching = intersecting(attempt);
            if (touching == null && (action == null || action == ActionId.GENTLE_APPROACH)) return result("CONTACT_UNAVAILABLE");
            var food = action == null || action == ActionId.OFFER_FOOD
                    ? control.heldFood(attempt.store, actor.getReference(),
                            attempt.store.getComponent(attempt.target, NPCComponent.getComponentType())) : null;
            boolean canSaveFood = food != null && control.nativeFood().supports(world);
            var facts = new TamingResolver.Facts(true, true, true, true, true, BigDecimal.valueOf(distance),
                    food == null || (action == null && !canSaveFood) ? 0 : food.stack().getQuantity(), Boolean.TRUE.equals(touching));
            var turn = action == null ? resolver.automaticStep(state, facts)
                    : resolver.turn(state, new TamingResolver.Request(expectedTurn, resolver.cue(state), action), facts);
            if (turn instanceof TamingResolver.Rejected rejected) return result(rejected.reason() + " " + status(saved));
            var move = (TamingResolver.Turn) turn;
            if (action == null && move.action() == ActionId.GENTLE_TOUCH && !PetAnimations.canPetSafely(player, attempt.store)) {
                return result("CONTACT_UNAVAILABLE");
            }
            var next = before.after(turn, clock.instant());
            if (move.foodItems() > 0) {
                if (!canSaveFood) logger.atWarning().log("Genesis food cannot be saved: %s", control.nativeFood().unsupportedReason(world));
                return canSaveFood ? feed(attempt, permit, food, next, move, facing) : result("FOOD_PERSISTENCE_UNAVAILABLE");
            }
            return attempt.backend.use(repo -> repo.save(UUID.randomUUID(), actor.getUuid(), saved.version(), next))
                    .thenComposeAsync(receipt -> accepted(attempt, move, receipt, facing), world);
        });
    }

    private CompletableFuture<String> settleAfter(Attempt attempt, CompletableFuture<String> action) {
        return action.whenCompleteAsync((message, failure) -> {
            if (failure != null) close(attempt);
            settled(attempt);
        }, attempt.world);
    }

    private CompletableFuture<String> feed(Attempt attempt, NpcControlRuntime.GameAdmission permit, WolfFood food,
                                           TamingSessionSnapshot next, TamingResolver.Turn turn, Direction facing) {
        var backend = attempt.backend;
        var nativeFood = control.nativeFood();
        var actor = attempt.actor;
        var player = actor.getReference();
        var previous = nativeFood.live(attempt.store, player);
        var current = attempt.saved;
        // A primary native baseline makes an absent new receipt recoverable even on the first feeding.
        var baseline = previous.isEmpty() ? nativeFood.save(attempt.world, attempt.store, actor) : CompletableFuture.<Void>completedFuture(null);
        return baseline.thenCompose(ignored -> nativeFood.saved(actor.getUuid())).thenCompose(persisted -> {
                    if (!previous.equals(persisted))
                        return CompletableFuture.<Optional<PreparedFood>>failedFuture(new IllegalStateException("FOOD_PENDING_REVIEW"));
                    return backend.use(repo -> repo.prepareFood(UUID.randomUUID(), current, food.slot(),
                            food.stack().getItemId(), food.stack().getQuantity(), previous, next));
                })
                .thenComposeAsync(reserved -> {
                    if (reserved.isEmpty()) return result("FOOD_PENDING_REVIEW");
                    var prepared = reserved.orElseThrow();
                    var debit = prepared.debit();
                    attempt.foodUnsettled = true;
                    if (attempt.ended || !contact.active(attempt.request.npc(), attempt.actor)
                            || !control.gameCurrent(attempt.request, attempt.actor, attempt.world, attempt.store, backend, permit)
                            || !nativeFood.supports(attempt.world) || player != actor.getReference()
                            || !previous.equals(nativeFood.live(attempt.store, player))) {
                        return cancelPreparedFood(attempt, prepared);
                    }
                    var receipt = nativeFood.install(attempt.store, player);
                    if (!food.takeOne(attempt.store, player)) return cancelPreparedFood(attempt, prepared);
                    receipt.set(debit.operation());
                    return nativeFood.save(attempt.world, attempt.store, actor)
                            .thenCompose(ignored -> nativeFood.saved(actor.getUuid()))
                            .thenCompose(savedReceipt -> {
                                if (prepared.recoveryFor(savedReceipt) != PreparedFood.Recovery.COMMIT)
                                    return CompletableFuture.failedFuture(new IllegalStateException("FOOD_PENDING_REVIEW"));
                                return backend.use(repo -> repo.savePaidFood(debit, next));
                            })
                            .thenComposeAsync(saved -> {
                                attempt.foodUnsettled = false;
                                logger.atInfo().log("Genesis retaming food accepted turn=%s item=%s units=1", debit.turn(), debit.item());
                                return accepted(attempt, turn, saved, facing);
                            }, attempt.world);
                }, attempt.world);
    }

    private CompletableFuture<String> cancelPreparedFood(Attempt attempt, PreparedFood prepared) {
        return attempt.backend.use(repo -> repo.cancelFood(prepared.debit())).thenApplyAsync(ignored -> {
            attempt.foodUnsettled = false;
            return "FOOD_OR_CONTACT_CHANGED";
        }, attempt.world);
    }

    private CompletableFuture<Void> recoverFood(Attempt attempt) {
        var actor = attempt.actor;
        var nativeFood = control.nativeFood();
        return attempt.backend.use(repo -> repo.pendingFood(actor.getUuid())).thenComposeAsync(found -> {
            if (found.isEmpty()) return CompletableFuture.completedFuture(null);
            var prepared = found.orElseThrow();
            if (!nativeFood.supports(attempt.world)
                    || HytaleContactAuthorization.inspectIdentity(attempt.request, actor, attempt.world, attempt.store).actor() != Gate.PASS)
                return CompletableFuture.failedFuture(new IllegalStateException("FOOD_PENDING_REVIEW"));
            var player = actor.getReference();
            return nativeFood.saved(actor.getUuid()).handle((persisted, failure) -> {
                if (failure != null) throw new IllegalStateException("FOOD_PENDING_REVIEW", failure);
                return persisted;
            }).thenComposeAsync(persisted -> {
                if (!player.isValid() || actor.getReference() != player || !persisted.equals(nativeFood.live(attempt.store, player)))
                    return CompletableFuture.failedFuture(new IllegalStateException("FOOD_PENDING_REVIEW"));
                return switch (prepared.recoveryFor(persisted)) {
                    case CANCEL -> attempt.backend.use(repo -> repo.cancelFood(prepared.debit())).thenRun(() ->
                            logger.atInfo().log("Genesis recovered food turn without a native debit"));
                    case COMMIT -> attempt.backend.use(repo -> repo.recoverPaidFood(prepared)).thenAccept(ignored ->
                            logger.atInfo().log("Genesis recovered food turn from the saved native receipt"));
                    case REVIEW -> CompletableFuture.failedFuture(new IllegalStateException("FOOD_PENDING_REVIEW"));
                };
            }, attempt.world);
        }, attempt.world);
    }

    /** The animal answers an accepted turn while its contact is still live; a cosmetic failure never ends the contact. */
    private CompletableFuture<String> accepted(Attempt attempt, TamingResolver.Turn turn, StoredSession receipt, Direction facing) {
        attempt.saved = receipt;
        if (attempt.wild) receipt.snapshot().truceUntil().ifPresent(until ->
                control.grantTamingTruce(attempt.request.npc(), attempt.actor, until));
        if (attempt.ended) return result("CONTACT_ENDED");
        if (attempt.wild) control.invalidateFoodCooldown(attempt.target);
        long reactionNanos = 0;
        try {
            reactionNanos = ContactReactions.show(control, turn, attempt.target, attempt.actor.getReference(), attempt.store, facing);
        } catch (RuntimeException cosmetic) {
            logger.atWarning().withCause(cosmetic).log("Genesis contact reaction was not shown");
        }
        try {
            WildObservationPage.updateContact(attempt.actor, attempt.store, attempt.target, receipt.snapshot());
        } catch (RuntimeException cosmetic) {
            logger.atWarning().withCause(cosmetic).log("Genesis contact card was not updated");
        }
        if (receipt.snapshot().state().outcome() == TamingResolver.Outcome.ACTIVE) return result(status(receipt));
        if (reactionNanos <= 0) return finishTurn(attempt, receipt);
        contact.holdAttention(attempt.request.npc(), attempt.actor, System.nanoTime() + reactionNanos);
        var played = new CompletableFuture<Void>();
        control.scheduleOnWorld(attempt.world, () -> played.complete(null), reactionNanos, TimeUnit.NANOSECONDS);
        return played.thenCompose(ignored -> finishTurn(attempt, receipt));
    }

    private CompletableFuture<String> finishTurn(Attempt attempt, StoredSession receipt) {
        if (attempt.ended) return result("CONTACT_ENDED");
        if (receipt.snapshot().state().outcome() == TamingResolver.Outcome.SUCCEEDED) return adopt(attempt);
        outcomeSound(attempt, false);
        close(attempt);
        return result(status(receipt));
    }

    String inspect(PlayerRef actor, World world) {
        var attempt = find(actor, world);
        if (attempt == null || attempt.ended || !contact.active(attempt.request.npc(), actor)) return "NO_CONTACT";
        return attempt.busy || attempt.saved == null ? "ACTION_PENDING" : status(attempt.saved);
    }

    TamingResolver.State activeState(PlayerRef actor, World world) {
        var view = activeContact(actor, world);
        return view == null || view.snapshot() == null ? null : view.snapshot().state();
    }

    record ActiveContact(Ref<EntityStore> target, StorageRuntime backend, TamingSessionSnapshot snapshot) {}

    ActiveContact activeContact(PlayerRef actor, World world) {
        var attempt = find(actor, world);
        if (attempt == null || attempt.ended || !contact.active(attempt.request.npc(), actor)) return null;
        return new ActiveContact(attempt.target, attempt.backend, attempt.saved == null ? null : attempt.saved.snapshot());
    }

    boolean wantsTouch(PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        var attempt = activeContact(actor, store.getExternalData().getWorld());
        if (attempt == null || attempt.target() != target || attempt.snapshot() == null) return false;
        return wantsTouch(attempt.snapshot().state(), ReleasedWolfContact.distance(store, target, player));
    }

    static boolean wantsTouch(TamingResolver.State state, double distance) {
        if (!Double.isFinite(distance) || distance < 0) return false;
        var resolver = new TamingResolver(state.context());
        var facts = new TamingResolver.Facts(true, true, true, true, true, BigDecimal.valueOf(distance), 0, false);
        var result = resolver.turn(state, new TamingResolver.Request(state.turns(), resolver.cue(state), ActionId.GENTLE_TOUCH), facts);
        return result instanceof TamingResolver.Turn turn && turn.band() != Band.MISMATCH;
    }

    private CompletableFuture<NpcControlRuntime.GameAdmission> prepare(Attempt attempt) {
        try {
            return attempt.wild ? control.prepareWildGame(attempt.request, attempt.actor, attempt.world, attempt.store, ADMISSION_BUDGET)
                    : control.prepareGame(attempt.request, attempt.actor, attempt.world, attempt.store, ADMISSION_BUDGET);
        } catch (RuntimeException denied) {
            return CompletableFuture.failedFuture(denied);
        }
    }

    private CompletableFuture<String> adopt(Attempt attempt) {
        var saved = attempt.saved;
        return prepare(attempt).thenCompose(permit -> {
            if (attempt.ended || !permit.state().currentAttempt() || !permit.state().session().equals(saved)
                    || !contact.active(attempt.request.npc(), attempt.actor)) return result("FINISH_REQUIRES_CONTACT");
            var roleBinding = Optional.ofNullable(attempt.wild ? permit.binding() : null);
            return attempt.backend.use(repo -> repo.commitAdoption(UUID.randomUUID(), attempt.actor.getUuid(),
                            attempt.request.npc(), saved.snapshot().sessionId(), saved.version(), roleBinding))
                    .thenComposeAsync(receipt -> {
                         attempt.adopted = true;
                         outcomeSound(attempt, true);
                         close(attempt);
                         try {
                             control.showAdoption(attempt.actor, receipt.npc(), attempt.store);
                         } catch (RuntimeException cosmetic) {
                             logger.atWarning().withCause(cosmetic).log("Genesis adoption celebration was not shown");
                         }
                         if (!attempt.wild) logger.atInfo().log("Genesis retaming ADOPTED same NPC; owner committed");
                         return attempt.wild ? awaitOwnedRole(attempt, System.nanoTime() + Duration.ofSeconds(5).toNanos())
                                 : result("ADOPTED");
                     }, attempt.world);
        });
    }

    private void outcomeSound(Attempt attempt, boolean success) {
        try {
            if (attempt.actor.isValid())
                SoundUtil.playSoundEvent2dToPlayer(attempt.actor,
                        success ? "SFX_Sleep_Success" : "SFX_Sleep_Fail", SoundCategory.SFX);
        } catch (RuntimeException cosmetic) {
            logger.atWarning().withCause(cosmetic).log("Genesis taming outcome sound was not played");
        }
    }

    private CompletableFuture<String> awaitOwnedRole(Attempt attempt, long deadline) {
        return attempt.backend.use(repo -> repo.loadNpcControlState(attempt.request.npc()))
                .thenComposeAsync(state -> {
                    if (state.filter(value -> value.roleInstalled() && value.claim()
                            .flatMap(claim -> claim.owner()).filter(attempt.actor.getUuid()::equals).isPresent()).isPresent()) {
                        logger.atInfo().log("Genesis wild taming ADOPTED, native role confirmed on original UUID");
                        return result("ADOPTED");
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return result("ADOPTION_PENDING");
                    var next = new CompletableFuture<String>();
                    try {
                        control.scheduleOnWorld(attempt.world, () -> {
                            if (next.isDone()) return;
                            awaitOwnedRole(attempt, deadline).whenComplete((message, failure) -> {
                                if (failure == null) {
                                    next.complete(message);
                                } else {
                                    next.completeExceptionally(failure);
                                }
                            });
                        }, 250, TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException stopping) {
                        return result("ADOPTION_PENDING");
                    }
                    return next.completeOnTimeout("ADOPTION_PENDING", remaining, TimeUnit.NANOSECONDS);
                }, attempt.world);
    }

    private void close(Attempt attempt) {
        if (!attempt.ownsFocus || !contact.cancel(attempt.actor, attempt.world)) ended(attempt);
    }

    private void ended(Attempt attempt) {
        attempt.ended = true;
        try {
            var ref = attempt.actor.getReference();
            if (ref != null && ref.isValid() && ref.getStore() == attempt.store) control.petAnimations().stopWildLoop(ref, attempt.store);
            WildObservationPage.updateContact(attempt.actor, attempt.store, attempt.target, null);
        } catch (RuntimeException cosmetic) {
            logger.atWarning().withCause(cosmetic).log("Genesis contact visuals were not cleared");
        }
        if (!attempt.busy) release(attempt);
    }

    private void settled(Attempt attempt) {
        attempt.busy = false;
        if (attempt.ended) release(attempt);
    }

    private void release(Attempt attempt) {
        var actor = attempt.actor.getUuid();
        if (attempts.get(actor) != attempt || attempt.releasing) return;
        var saved = attempt.saved;
        if (attempt.adopted || attempt.foodUnsettled || saved == null || (saved.snapshot().state().outcome() != TamingResolver.Outcome.ACTIVE
                && !(attempt.attacked && saved.snapshot().state().outcome() == TamingResolver.Outcome.SUCCEEDED))) {
            attempts.remove(actor, attempt);
            return;
        }
        attempt.releasing = true;
        var before = saved.snapshot();
        var resolver = new TamingResolver(before.state().context());
        var transition = attempt.attacked ? resolver.attacked(before.state()) : resolver.interrupt(before.state());
        var after = before.after(transition, clock.instant());
        var operation = UUID.randomUUID();
        attempt.backend.use(repo -> attempt.attacked
                        ? repo.saveContactHit(operation, actor, saved.version(), after, attempt.request.npc())
                        : repo.save(operation, actor, saved.version(), after))
                .whenComplete((stored, failure) -> {
                    if (attempt.wild) control.invalidateFoodCooldown(attempt.target);
                    attempts.remove(actor, attempt);
                    if (failure != null) logger.atWarning().log("Genesis retaming interruption was not stored; a new live admission is required");
                });
    }

    private Attempt find(PlayerRef actor, World world) {
        var attempt = attempts.get(actor.getUuid());
        return attempt != null && attempt.actor == actor && attempt.world == world ? attempt : null;
    }

    private static Boolean intersecting(Attempt attempt) {
        var a = bounds(attempt.store, attempt.target);
        var b = bounds(attempt.store, attempt.actor.getReference());
        return a == null || b == null ? null : a.isIntersecting(b);
    }

    private static Box bounds(Store<EntityStore> store, Ref<EntityStore> ref) {
        var box = store.getComponent(ref, BoundingBox.getComponentType());
        var transform = store.getComponent(ref, TransformComponent.getComponentType());
        return box == null || transform == null ? null : new Box(box.getBoundingBox()).offset(transform.getPosition());
    }

    private static String status(StoredSession saved) {
        var state = saved.snapshot().state();
        if (state.outcome() != TamingResolver.Outcome.ACTIVE) return retryStatus(saved);
        var cue = new TamingResolver(state.context()).cue(state);
        var mode = state.context().policy().minigameEnabled() ? "" : " AUTO";
        return "TURN " + state.turns() + " " + cue + " TRUST " + state.trust() + " FEAR " + state.fear() + mode;
    }

    private static String retryStatus(StoredSession saved) {
        var snapshot = saved.snapshot();
        return snapshot.retryAt().map(deadline -> snapshot.state().outcome() + " RETRY_AT " + deadline)
                .orElse(snapshot.state().outcome().name());
    }

    private static CompletableFuture<String> result(String message) {
        return CompletableFuture.completedFuture(message);
    }
}
