package dev.ifelse.zirion.genesis.persistence.progression;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Row;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock.Checkpoint;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.State;
import dev.ifelse.zirion.genesis.core.progression.TrainingProgress;
import dev.ifelse.zirion.genesis.core.progression.TrainingProgress.Award;
import dev.ifelse.zirion.genesis.core.progression.TrainingRules.Action;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static dev.ifelse.zirion.genesis.core.progression.TrainingRules.FIRST_TRAIL;

/** Applies server-confirmed results. Verification of ownership, world activity and valid task sources is upstream. */
public final class TrainingRepository {
    private static final RulesetVersion TRAINING = format("pet_training");
    private static final RulesetVersion NOVELTY = format("training_novelty");
    private static final RulesetVersion TRAIL = format("first_trail_credit");
    private static final ContentId COMPLETE = ContentId.parse("genesis:confirm_training_result");
    private static final ContentId REMEMBER_TRAIL = ContentId.parse("genesis:remember_first_trail");

    public sealed interface Result permits Mission, Repeated, Adventure, ClaimTrail {}
    public record Mission(ContentId id) implements Result {
        public Mission { Objects.requireNonNull(id); }
    }
    public record Repeated(Action action, UUID context, Instant at) implements Result {
        public Repeated {
            Objects.requireNonNull(action);
            Objects.requireNonNull(context);
            Objects.requireNonNull(at);
        }
    }
    public record Adventure(ContentId achievement) implements Result {
        public Adventure { Objects.requireNonNull(achievement); }
    }
    public record ClaimTrail() implements Result {}

    public record Confirmed(UUID creature, Version growthVersion, GrowthRepository.Authority authority, Result result,
                            List<BigDecimal> eligibleMentorBonuses) {
        public Confirmed {
            Objects.requireNonNull(creature);
            Objects.requireNonNull(growthVersion);
            Objects.requireNonNull(authority);
            Objects.requireNonNull(result);
            eligibleMentorBonuses = List.copyOf(eligibleMentorBonuses);
        }
    }

    public record Progress(long xp, List<String> missions, List<String> achievements) {
        public Progress {
            if (xp < 0) throw new IllegalArgumentException("Negative XP");
            missions = orderedIds(missions);
            achievements = orderedIds(achievements);
        }

        private Progress add(Award award, ContentId mission, ContentId achievement) {
            var completed = new TreeSet<>(missions);
            var distinct = new TreeSet<>(achievements);
            if (mission != null && !completed.add(mission.toString())) throw new IllegalStateException("Mission already completed");
            if (achievement != null) distinct.add(achievement.toString());
            return new Progress(xp + Math.min(award.xp(), Long.MAX_VALUE - xp), List.copyOf(completed), List.copyOf(distinct));
        }
    }

    public record Applied(long totalXp, long earnedXp, int bond) {}

    private record Credit(UUID owner, UUID claimedBy) {}
    private record History(List<String> times) {}
    private record Plan(Award award, ContentId mission, ContentId achievement, List<Change> extra) {}

    private final StateLedger ledger;
    private final GrowthRepository growth;
    private final Executor codecs;

    public TrainingRepository(StateLedger ledger, GrowthRepository growth, Executor codecs) {
        this.ledger = Objects.requireNonNull(ledger);
        this.growth = Objects.requireNonNull(growth);
        this.codecs = Objects.requireNonNull(codecs);
    }

    /** Called only for a server-verified first trail found before the player has a companion. */
    public CompletableFuture<Void> rememberFirstTrail(UUID eventId, UUID actor) {
        var credit = new Credit(actor, null);
        var bytes = GrowthSnapshots.bytes(credit);
        var operation = new OperationKey(eventId, actor, REMEMBER_TRAIL, bytes);
        var create = change(key(TRAIL, actor), Optional.empty(), 0, TRAIL, credit);
        return ledger.commit(new Commit(operation, List.of(create), List.of(), bytes)).thenApply(ignored -> null);
    }

    public CompletableFuture<Progress> load(UUID creature) {
        return ledger.read(key(TRAINING, creature)).thenApplyAsync(TrainingRepository::progress, codecs);
    }

    public CompletableFuture<Applied> confirm(UUID eventId, UUID actor, Confirmed input, TrainingProgress policy) {
        var creature = input.creature();
        var operation = new OperationKey(eventId, actor, COMPLETE, GrowthSnapshots.bytes(List.of(creature, canonical(input.result()))));
        return ledger.lookup(operation).thenComposeAsync(found -> {
            if (found.isPresent()) return CompletableFuture.completedFuture(applied(found.orElseThrow()));
            validateFence(input);
            return growth.load(creature).thenComposeAsync(row -> confirm(operation, input, policy, row.orElseThrow()), codecs);
        }, codecs).exceptionallyCompose(failure -> ledger.lookup(operation).thenComposeAsync(found ->
                found.isPresent() ? CompletableFuture.completedFuture(applied(found.orElseThrow()))
                        : CompletableFuture.failedFuture(failure), codecs));
    }

    private CompletableFuture<Applied> confirm(OperationKey operation, Confirmed input, TrainingProgress policy,
                                               GrowthRepository.Stored age) {
        if (!age.version().equals(input.growthVersion())) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
        if (age.checkpoint().absent()) throw new IllegalStateException("Training requires active play");
        var key = key(TRAINING, input.creature());
        return ledger.read(key)
                .thenCombineAsync(plan(operation.actor(), input, policy, age.checkpoint().growth().stage()), ResultRows::new, codecs)
                .thenComposeAsync(rows -> commit(operation, input, age, key, rows), codecs);
    }

    private record ResultRows(Optional<Row> training, Plan plan) {}

    private CompletableFuture<Plan> plan(UUID actor, Confirmed input, TrainingProgress policy, Stage age) {
        var mentors = input.eligibleMentorBonuses();
        return switch (input.result()) {
            case Mission mission when !FIRST_TRAIL.equals(mission.id()) ->
                    CompletableFuture.completedFuture(new Plan(policy.mission(age, mission.id(), mentors), mission.id(), null, List.of()));
            case Mission ignored -> firstTrail(actor, input.creature(), policy.mission(age, FIRST_TRAIL, mentors), false);
            case ClaimTrail ignored -> {
                if (age != Stage.JUVENILE) throw new IllegalStateException("First trail credit requires a juvenile");
                yield firstTrail(actor, input.creature(), policy.mission(age, FIRST_TRAIL, mentors), true);
            }
            case Adventure adventure ->
                    CompletableFuture.completedFuture(new Plan(policy.adventure(age), null, adventure.achievement(), List.of()));
            case Repeated repeated -> repeat(input.creature(), policy, age, mentors, repeated);
        };
    }

    private CompletableFuture<Plan> firstTrail(UUID actor, UUID creature, Award award, boolean claim) {
        var key = key(TRAIL, actor);
        return ledger.read(key).thenApplyAsync(found -> {
            if (claim) {
                var credit = read(found.orElseThrow(), TRAIL, Credit.class);
                if (!actor.equals(credit.owner()) || credit.claimedBy() != null) {
                    throw new IllegalStateException("First trail credit already used");
                }
            } else if (found.isPresent()) {
                throw new IllegalStateException("First trail already recorded");
            }
            return new Plan(award, FIRST_TRAIL, null,
                    List.of(change(key, found, 0, TRAIL, new Credit(actor, creature))));
        }, codecs);
    }

    private CompletableFuture<Plan> repeat(UUID creature, TrainingProgress policy, Stage age, List<BigDecimal> mentors,
                                          Repeated result) {
        var source = GrowthSnapshots.bytes(List.of(creature, result.action().key(), result.context()));
        var key = key(NOVELTY, UUID.nameUUIDFromBytes(source.copy()));
        return ledger.read(key).thenApplyAsync(found -> {
            var history = found.map(row -> read(row, NOVELTY, History.class).times()).orElseGet(List::of)
                    .stream().map(Instant::parse).toList();
            var applied = policy.repeat(age, result.action(), history, result.at(), mentors);
            var next = new History(applied.history().stream().map(Instant::toString).toList());
            return new Plan(applied.award(), null, null, List.of(change(key, found, 0, NOVELTY, next)));
        }, codecs);
    }

    private CompletableFuture<Applied> commit(OperationKey operation, Confirmed input, GrowthRepository.Stored age,
                                              Key key, ResultRows rows) {
        var plan = rows.plan();
        var before = progress(rows.training());
        var next = before.add(plan.award(), plan.mission(), plan.achievement());
        var authority = input.authority();
        long epoch = authority.version().activationEpoch();
        var changes = new ArrayList<>(plan.extra());
        changes.add(change(key, rows.training(), epoch, TRAINING, next));
        var guards = new HashMap<Key, Version>();
        guards.put(authority.key(), authority.version());
        int bond = bond(input.creature(), age, plan.award(), epoch, changes, guards);
        var result = new Applied(next.xp(), next.xp() - before.xp(), bond);
        return ledger.commit(new Commit(operation, changes, List.of(), GrowthSnapshots.bytes(result), guards))
                .thenApplyAsync(TrainingRepository::applied, codecs);
    }

    private static int bond(UUID creature, GrowthRepository.Stored age, Award award, long epoch, List<Change> changes,
                            Map<Key, Version> guards) {
        var current = age.checkpoint();
        var state = current.growth();
        int bond = Math.min(100, state.bond() + award.bond());
        if (bond == state.bond()) {
            guards.put(GrowthRepository.key(creature), age.version());
            return bond;
        }
        var next = new State(state.stage(), state.work(), state.activeSinceDecay(), state.needs(), bond,
                state.milestones(), state.availableAt());
        var checkpoint = new Checkpoint(next, current.through(), current.absent());
        changes.add(GrowthRepository.change(creature, age.version(), epoch, GrowthSnapshots.encode(creature, checkpoint)));
        return bond;
    }

    private static void validateFence(Confirmed input) {
        var authority = input.authority();
        if (!input.creature().equals(authority.key().id()) || GrowthRepository.key(input.creature()).equals(authority.key())
                || key(TRAINING, input.creature()).equals(authority.key())
                || authority.version().activationEpoch() < input.growthVersion().activationEpoch()) {
            throw new IllegalArgumentException("Invalid training authority fence");
        }
    }

    private static Progress progress(Optional<Row> row) {
        return row.map(value -> read(value, TRAINING, Progress.class)).orElseGet(() -> new Progress(0, List.of(), List.of()));
    }

    private static Applied applied(StateLedger.Receipt receipt) {
        return GrowthSnapshots.canonical(receipt.result(), Applied.class);
    }

    private static List<?> canonical(Result result) {
        return switch (result) {
            case Mission mission -> List.of("mission", mission.id().toString());
            case Repeated repeat -> List.of("repeat", repeat.action().key(), repeat.context(), repeat.at().toString());
            case Adventure adventure -> List.of("adventure", adventure.achievement().toString());
            case ClaimTrail ignored -> List.of("claim_trail");
        };
    }

    private static List<String> orderedIds(List<String> values) {
        values.forEach(ContentId::parse);
        return values.stream().distinct().sorted().toList();
    }

    private static RulesetVersion format(String path) { return new RulesetVersion(ContentId.parse("genesis:" + path), 1); }
    private static Key key(RulesetVersion format, UUID id) { return new Key(format.id(), id); }

    private static Change change(Key key, Optional<Row> before, long epoch, RulesetVersion format, Object next) {
        return new Change(key, before.map(Row::version), epoch, format, GrowthSnapshots.bytes(next), Optional.empty());
    }

    private static <T> T read(Row row, RulesetVersion format, Class<T> type) {
        if (!format.equals(row.format()) || row.npc().isPresent()) throw new IllegalArgumentException("Unknown training row");
        return GrowthSnapshots.canonical(row.payload(), type);
    }
}
