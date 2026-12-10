package dev.ifelse.zirion.genesis.persistence.breeding;

import com.google.gson.Gson;
import dev.ifelse.zirion.genesis.core.breeding.GenerationSeed;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingAdmission;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingContext;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingWorkflow;
import dev.ifelse.zirion.genesis.core.breeding.v2.Harmony;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Receipt;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Row;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** SQLite boundary for §16. Callers supply trusted, current evidence and version fences, never client facts. */
public final class BreedingRepository {
    private static final Gson JSON = new Gson();
    private static final RulesetVersion SESSION = format("breeding_session");
    private static final RulesetVersion PARENT = format("breeding_parent_lock");
    private static final RulesetVersion SLOT = format("breeding_spark_slot");

    public enum Stage { ROUNDS, PAUSED, READY, FAILED }

    /** Immutable genetics identity for the later Spark transaction. */
    public record ParentPin(UUID creatureId, String geneticsSha256, BreedingAdmission.Age age, int welfare) {
        public ParentPin {
            Objects.requireNonNull(creatureId);
            if (geneticsSha256 == null || !geneticsSha256.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Expected parent genetics digest");
            if ((age != BreedingAdmission.Age.ADULT && age != BreedingAdmission.Age.VETERAN) || welfare < 0 || welfare > 100)
                throw new IllegalArgumentException("Invalid admitted parent state");
        }

        public static ParentPin of(BreedingAdmission.Parent admitted) {
            var parent = admitted.genetics();
            var genome = parent.genome();
            var canonical = new StringBuilder().append(parent.form().hybridGraph().reference()).append('|')
                    .append(parent.form().hybridGraph().sha256()).append('|').append(parent.form().historicalForm()).append('|')
                    .append(genome.geneSchema().reference()).append('|').append(genome.geneSchema().sha256())
                    .append('|').append(genome.familyId());
            genome.genes().forEach((gene, pair) -> canonical.append('|').append(gene)
                    .append('|').append(pair.first()).append('|').append(pair.second()));
            return new ParentPin(parent.creatureId(), GameplayRules.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)),
                    admitted.age(), admitted.welfare());
        }
    }

    /** Internal server model. Do not send this snapshot, expected answers or seed to a client. */
    public record Session(UUID id, UUID actor, ParentPin first, ParentPin second, ContentId family,
                          boolean sameForm, double distance, int familySuccesses, int slot, long seed, BreedingWorkflow.Mode mode,
                          ServerConfig.Breeding config, GameplayRules.Breeding rules, Harmony.Puzzle puzzle,
                          long startedAt, long expiresAt, long resumeUntil, Stage stage, List<Integer> rounds, int score) {
        public Session {
            Objects.requireNonNull(id); Objects.requireNonNull(actor); Objects.requireNonNull(first); Objects.requireNonNull(second);
            Objects.requireNonNull(family); Objects.requireNonNull(mode); Objects.requireNonNull(config);
            Objects.requireNonNull(rules); Objects.requireNonNull(puzzle); Objects.requireNonNull(stage);
            rounds = List.copyOf(rounds);
            if (first.creatureId().equals(second.creatureId()) || slot < 0 || expiresAt <= startedAt
                    || first.welfare() < rules.minimumWelfare() || second.welfare() < rules.minimumWelfare()
                    || !Double.isFinite(distance) || distance < 0 || distance > rules.parentDistance() || familySuccesses < 0
                    || !puzzle.environment().safeSpace()
                    || (stage == Stage.PAUSED && (resumeUntil < startedAt || resumeUntil > expiresAt))
                    || (stage != Stage.PAUSED && resumeUntil != 0)
                    || rounds.size() > 3 || rounds.stream().anyMatch(value -> value != rules.correct() && value != rules.safe() && value != rules.wrong())
                    || (mode == BreedingWorkflow.Mode.AUTO && !rounds.isEmpty())
                    || ((stage == Stage.ROUNDS || stage == Stage.PAUSED) && (mode != BreedingWorkflow.Mode.MANUAL || rounds.size() == 3))
                    || score != (rounds.size() == 3 ? Harmony.total(rounds) : 0))
                throw new IllegalArgumentException("Invalid breeding session");
        }

        public Harmony.Quote quote() {
            if (stage != Stage.READY && stage != Stage.FAILED) throw new IllegalStateException("Harmony is unfinished");
            return Harmony.quote(config, sameForm, puzzle.environment().score(rules), score, rounds.size() == 3);
        }

        public GenerationSeed generationSeed() { return new GenerationSeed(seed); }

        public Harmony.RoundView nextRound() {
            if (stage != Stage.ROUNDS) throw new IllegalStateException("Harmony round is unavailable");
            return puzzle.view(rules, rounds.size() + 1);
        }

        /** Kept separate from the cosmetic puzzle; the same stored seed gives exactly one possible outcome. */
        public boolean succeeds() {
            var chance = quote().probability();
            var draw = new Random(generationSeed().forStream(GenerationSeed.Stream.ATTEMPT)).nextDouble();
            return new BigDecimal(draw).compareTo(chance) < 0;
        }

        private Session next(Stage stage, List<Integer> scores, long resumeUntil) {
            return new Session(id, actor, first, second, family, sameForm, distance, familySuccesses, slot, seed, mode, config, rules, puzzle,
                    startedAt, expiresAt, resumeUntil, stage, scores, scores.size() == 3 ? Harmony.total(scores) : 0);
        }

        private Session withSlot(int index) {
            return new Session(id, actor, first, second, family, sameForm, distance, familySuccesses, index, seed, mode, config,
                    rules, puzzle, startedAt, expiresAt, resumeUntil, stage, rounds, score);
        }
    }

    public record StoredSession(Session session, Version version) {}
    private record ParentLock(UUID creature, UUID active, long cooldownUntil) {}
    private record Slot(UUID owner, int index, UUID active) {}
    private record Parents(Row first, Row second) {}
    private record AvailableSlot(Row row, int index) {}
    private record PendingReserve(OperationKey operation, CompletableFuture<StoredSession> result) {}

    private final StateLedger ledger;
    private final Executor codecs;
    private final Clock clock;
    private final Map<UUID, PendingReserve> pendingReserves = new ConcurrentHashMap<>();

    public BreedingRepository(StateLedger ledger, Executor codecs, Clock clock) {
        this.ledger = Objects.requireNonNull(ledger);
        this.codecs = Objects.requireNonNull(codecs);
        this.clock = Objects.requireNonNull(clock);
    }

    /** The session ID is a server-issued idempotency key. Upgrade and family history come from trusted server state. */
    public CompletableFuture<StoredSession> reserve(UUID sessionId, UUID actor, BreedingContext context,
            BreedingAdmission.Evidence evidence, BreedingWorkflow.Mode mode, boolean upgraded,
            Harmony.Puzzle puzzle, Supplier<GenerationSeed> seed, Map<Key, Version> evidenceVersions) {
        var first = evidence.first().genetics();
        var second = evidence.second().genetics();
        var operation = operation(sessionId, actor, "reserve_breeding_slot", sessionId,
                first.creatureId(), second.creatureId(), mode);
        var fences = Map.copyOf(evidenceVersions);
        var pending = new PendingReserve(operation, new CompletableFuture<>());
        var inFlight = pendingReserves.putIfAbsent(sessionId, pending);
        if (inFlight != null) {
            if (!inFlight.operation().equals(operation))
                return CompletableFuture.failedFuture(new LedgerConflict(LedgerConflict.Reason.OPERATION_ID_COLLISION));
            return inFlight.result().copy();
        }
        ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return replay(prior.orElseThrow());
            var result = BreedingAdmission.check(context, actor, sessionId, evidence, mode);
            if (result != BreedingAdmission.Result.ALLOWED)
                return CompletableFuture.failedFuture(new IllegalStateException("Breeding admission: " + result));
            if (!puzzle.environment().equals(evidence.environment()))
                return CompletableFuture.failedFuture(new IllegalArgumentException("Puzzle environment differs from admission"));
            var policy = context.config().lifeSparks();
            int capacity = upgraded ? policy.upgradedCradleCapacity() : policy.initialCradleCapacity();
            var config = context.config().breeding();
            var rules = context.catalogs().gameplayRules().breeding();
            var a = ParentPin.of(evidence.first());
            var b = ParentPin.of(evidence.second());
            boolean sameForm = first.form().historicalForm().equals(second.form().historicalForm());
            return reserve(operation, a, b, capacity, () -> {
                long now = clock.millis();
                return new Session(sessionId, actor, a, b, evidence.family(), sameForm, evidence.distance(), evidence.familySuccesses(), 0,
                        seed.get().value(), mode, config, rules, puzzle, now,
                        Math.addExact(now, Duration.ofMinutes(config.maxActiveSessionMinutes()).toMillis()), 0,
                        mode == BreedingWorkflow.Mode.AUTO ? Stage.READY : Stage.ROUNDS, List.of(), 0);
            }, fences, capacity);
        }, codecs).whenComplete((saved, failure) -> {
            pendingReserves.remove(sessionId, pending);
            if (failure == null) {
                pending.result().complete(saved);
            } else {
                pending.result().completeExceptionally(cause(failure));
            }
        });
        return pending.result().copy();
    }

    private CompletableFuture<StoredSession> reserve(OperationKey operation, ParentPin a, ParentPin b, int capacity,
                                                   Supplier<Session> proposal, Map<Key, Version> fences, int remainingRetries) {
        var actor = operation.actor();
        var first = key(PARENT, a.creatureId());
        var second = key(PARENT, b.creatureId());
        var parents = ledger.read(first).thenCombine(ledger.read(second), (left, right) -> {
            long now = clock.millis();
            checkAvailable(left, a.creatureId(), now);
            checkAvailable(right, b.creatureId(), now);
            return new Parents(left.orElse(null), right.orElse(null));
        });
        return parents.thenComposeAsync(locks -> availableSlot(actor, 0, capacity).thenCompose(slot -> {
            var snapshot = proposal.get();
            var pending = snapshot.withSlot(slot.index());
            var changes = List.of(change(key(SESSION, pending.id()), null, SESSION, pending),
                    change(first, locks.first(), PARENT, new ParentLock(a.creatureId(), pending.id(), 0)),
                    change(second, locks.second(), PARENT, new ParentLock(b.creatureId(), pending.id(), 0)),
                    change(slotKey(actor, slot.index()), slot.row(), SLOT, new Slot(actor, slot.index(), pending.id())));
            return commit(operation, pending, changes, fences).exceptionallyCompose(failure -> {
                if (remainingRetries == 0 || !(cause(failure) instanceof LedgerConflict conflict)
                        || conflict.reason() != LedgerConflict.Reason.STALE_VERSION)
                    return CompletableFuture.failedFuture(cause(failure));
                return ledger.lookup(operation).thenCompose(prior -> prior.isPresent() ? replay(prior.orElseThrow())
                        : reserve(operation, a, b, capacity, () -> snapshot, fences, remainingRetries - 1));
            });
        }), codecs).exceptionallyCompose(failure -> replayOrFail(operation, failure));
    }

    private CompletableFuture<AvailableSlot> availableSlot(UUID actor, int index, int capacity) {
        if (index >= capacity) return CompletableFuture.failedFuture(new IllegalStateException("No free Spark slot"));
        var key = slotKey(actor, index);
        return ledger.read(key).thenComposeAsync(found -> {
            var row = found.orElse(null);
            if (row == null || slot(row, actor, index).active() == null)
                return CompletableFuture.completedFuture(new AvailableSlot(row, index));
            return availableSlot(actor, index + 1, capacity);
        }, codecs);
    }

    public CompletableFuture<Optional<StoredSession>> load(UUID id, UUID actor) {
        return ledger.read(key(SESSION, id)).thenApplyAsync(found ->
                found.map(row -> stored(row, id, actor)), codecs);
    }

    public CompletableFuture<StoredSession> answer(UUID operationId, UUID session, UUID actor, Version expected,
                                                   int round, Harmony.Answer answer) {
        return update(operation(operationId, actor, "score_harmony_round", session, expected, round, answer), session,
                expected, state -> {
                    require(state.stage() == Stage.ROUNDS && clock.millis() < state.expiresAt(), "Harmony is unavailable");
                    require(round == state.rounds().size() + 1, "Unexpected Harmony round");
                    var scores = new ArrayList<>(state.rounds());
                    scores.add(Harmony.roundScore(state.rules(), state.puzzle(), round, answer));
                    return state.next(round == 3 ? Stage.READY : Stage.ROUNDS, scores, 0);
                });
    }

    public CompletableFuture<StoredSession> pause(UUID operationId, UUID session, UUID actor, Version expected) {
        return update(operation(operationId, actor, "pause_harmony", session, expected), session, expected, state -> {
            long now = clock.millis();
            require(state.stage() == Stage.ROUNDS && now < state.expiresAt(), "Harmony is unavailable");
            long grace = Math.min(state.expiresAt(), Math.addExact(now, Duration.ofSeconds(state.config().disconnectGraceSeconds()).toMillis()));
            return state.next(Stage.PAUSED, state.rounds(), grace);
        });
    }

    public CompletableFuture<StoredSession> resume(UUID operationId, UUID session, UUID actor, Version expected) {
        return update(operation(operationId, actor, "resume_harmony", session, expected), session, expected, state -> {
            require(state.stage() == Stage.PAUSED && clock.millis() < state.resumeUntil(), "Resume window expired");
            return state.next(Stage.ROUNDS, state.rounds(), 0);
        });
    }

    public CompletableFuture<StoredSession> expire(UUID operationId, UUID session, UUID actor, Version expected) {
        return update(operation(operationId, actor, "expire_harmony", session, expected), session, expected, state -> {
            long now = clock.millis();
            require(state.stage() == Stage.PAUSED && now >= state.resumeUntil()
                    || state.stage() == Stage.ROUNDS && now >= state.expiresAt(), "Harmony deadline not reached");
            return state.next(Stage.READY, state.rounds(), 0);
        });
    }

    /** Failed rolls release the slot and commit both parent cooldowns in one transaction. A winning reservation stays held. */
    public CompletableFuture<StoredSession> settleFailure(UUID operationId, UUID session, UUID actor, Version expected) {
        var operation = operation(operationId, actor, "settle_failed_breeding", session, expected);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return replay(prior.orElseThrow());
            return requireSession(session, actor, expected).thenCompose(row -> {
                var state = stored(row, session, actor).session();
                require(state.stage() == Stage.READY && !state.succeeds(), "Expected a failed breeding roll");
                var first = key(PARENT, state.first().creatureId());
                var second = key(PARENT, state.second().creatureId());
                var occupied = slotKey(actor, state.slot());
                return ledger.read(first).thenCombine(ledger.read(second), (a, b) -> List.of(a.orElseThrow(), b.orElseThrow()))
                        .thenCombineAsync(ledger.read(occupied), (parents, held) -> {
                            var slot = held.orElseThrow();
                            require(session.equals(slot(slot, actor, state.slot()).active()), "Reservation no longer owns the slot");
                            long until = Math.addExact(clock.millis(), state.quote().cooldown().toMillis());
                            var writes = new ArrayList<Change>();
                            for (int i = 0; i < parents.size(); i++) {
                                var parent = parents.get(i);
                                UUID id = i == 0 ? state.first().creatureId() : state.second().creatureId();
                                require(session.equals(parent(parent, id).active()), "Reservation no longer owns a parent");
                                writes.add(change(parent.key(), parent, PARENT, new ParentLock(id, null, until)));
                            }
                            var failed = state.next(Stage.FAILED, state.rounds(), 0);
                            writes.add(change(row.key(), row, SESSION, failed));
                            writes.add(change(occupied, slot, SLOT, new Slot(actor, state.slot(), null)));
                            return commit(operation, failed, writes, Map.of());
                        }, codecs).thenCompose(result -> result);
            });
        }, codecs).exceptionallyCompose(failure -> replayOrFail(operation, failure));
    }

    private CompletableFuture<StoredSession> update(OperationKey operation, UUID session, Version expected,
                                                   java.util.function.UnaryOperator<Session> transition) {
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return replay(prior.orElseThrow());
            return requireSession(session, operation.actor(), expected).thenComposeAsync(row -> {
                var state = stored(row, session, operation.actor()).session();
                var next = transition.apply(state);
                return commit(operation, next, List.of(change(row.key(), row, SESSION, next)), Map.of());
            }, codecs);
        }, codecs).exceptionallyCompose(failure -> replayOrFail(operation, failure));
    }

    private CompletableFuture<Row> requireSession(UUID id, UUID actor, Version expected) {
        return ledger.read(key(SESSION, id)).thenApply(found -> {
            var row = found.orElseThrow();
            stored(row, id, actor);
            if (!expected.equals(row.version())) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
            return row;
        });
    }

    private CompletableFuture<StoredSession> commit(OperationKey operation, Session session, List<Change> changes,
                                                     Map<Key, Version> fences) {
        return ledger.commit(new Commit(operation, changes, List.of(), bytes(session), fences)).thenCompose(this::replay);
    }

    private CompletableFuture<StoredSession> replayOrFail(OperationKey operation, Throwable failure) {
        return ledger.lookup(operation).thenCompose(found -> found.isPresent() ? replay(found.orElseThrow())
                : CompletableFuture.failedFuture(cause(failure)));
    }

    private static Throwable cause(Throwable failure) {
        return failure instanceof CompletionException ? failure.getCause() : failure;
    }

    private CompletableFuture<StoredSession> replay(Receipt receipt) {
        var session = decode(receipt.result(), Session.class);
        return CompletableFuture.completedFuture(new StoredSession(session,
                Objects.requireNonNull(receipt.versions().get(key(SESSION, session.id())))));
    }

    private static StoredSession stored(Row row, UUID id, UUID actor) {
        var value = decode(row, SESSION, Session.class);
        require(id.equals(value.id()) && actor.equals(value.actor()), "Session scope differs");
        return new StoredSession(value, row.version());
    }

    private static Slot slot(Row row, UUID owner, int index) {
        var value = decode(row, SLOT, Slot.class);
        require(owner.equals(value.owner()) && index == value.index(), "Spark slot scope differs");
        return value;
    }

    private static ParentLock parent(Row row, UUID id) {
        var lock = decode(row, PARENT, ParentLock.class);
        require(id.equals(lock.creature()), "Breeding parent scope differs");
        return lock;
    }

    private static void checkAvailable(Optional<Row> found, UUID id, long now) {
        found.ifPresent(row -> {
            var lock = parent(row, id);
            require(lock.active() == null && lock.cooldownUntil() <= now, "Parent reserved or cooling down");
        });
    }

    private static Key key(RulesetVersion type, UUID id) { return new Key(type.id(), id); }
    private static Key slotKey(UUID actor, int index) {
        return key(SLOT, UUID.nameUUIDFromBytes(bytes(List.of(actor, index)).copy()));
    }
    private static RulesetVersion format(String id) { return new RulesetVersion(ContentId.parse("genesis:" + id), 1); }
    private static OperationKey operation(UUID id, UUID actor, String action, Object... request) {
        return new OperationKey(id, actor, ContentId.parse("genesis:" + action), bytes(request));
    }
    private static Change change(Key key, Row previous, RulesetVersion format, Object value) {
        return new Change(key, Optional.ofNullable(previous).map(Row::version), 0, format, bytes(value), Optional.empty());
    }
    private static ImmutableBytes bytes(Object value) { return new ImmutableBytes(JSON.toJson(value).getBytes(StandardCharsets.UTF_8)); }
    private static <T> T decode(Row row, RulesetVersion format, Class<T> type) {
        require(format.equals(row.format()) && row.version().activationEpoch() == 0 && row.npc().isEmpty(), "Unknown breeding record");
        return decode(row.payload(), type);
    }
    private static <T> T decode(ImmutableBytes payload, Class<T> type) {
        var value = JSON.fromJson(new String(payload.copy(), StandardCharsets.UTF_8), type);
        require(value != null && bytes(value).equals(payload), "Noncanonical breeding record");
        return value;
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
