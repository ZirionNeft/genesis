package dev.ifelse.zirion.genesis.persistence.progression;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Event;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Receipt;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock.Checkpoint;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock.Step;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Storage primitive for the lifecycle coordinator. The caller verifies the real creature and authority on the server. */
public final class GrowthRepository {
    private static final RulesetVersion FORMAT = new RulesetVersion(ContentId.parse("genesis:pet_growth"), 1);
    private static final ContentId APPLY = ContentId.parse("genesis:advance_pet_growth");
    public static final ContentId STAGE_CHANGED = ContentId.parse("genesis:pet_growth_stage_changed");
    private static final RulesetVersion EVENT_FORMAT = new RulesetVersion(STAGE_CHANGED, 1);

    public record Stored(Version version, Checkpoint checkpoint) {}

    /** Version of the authoritative lifecycle row at which the server collected the timing evidence. */
    public record Authority(Key key, Version version) {
        public Authority {
            Objects.requireNonNull(key);
            Objects.requireNonNull(version);
        }
    }

    private record StageChange(UUID creature, Stage from, Stage to, Version version) {}

    private final StateLedger ledger;
    private final Executor codecs;

    public GrowthRepository(StateLedger ledger, Executor codecs) {
        this.ledger = Objects.requireNonNull(ledger);
        this.codecs = Objects.requireNonNull(codecs);
    }

    /** Create-only change, to include in a birth transaction along with the authoritative creature record. */
    public static Change birth(UUID creature, Instant now, long activationEpoch, GrowthProgress rules) {
        var checkpoint = new Checkpoint(rules.start(Stage.INFANT), now, false);
        return new Change(key(creature), Optional.empty(), activationEpoch, FORMAT, GrowthSnapshots.encode(creature, checkpoint),
                Optional.empty());
    }

    public CompletableFuture<Optional<Stored>> load(UUID creature) {
        return ledger.read(key(creature)).thenApplyAsync(row -> row.map(value -> {
            if (!FORMAT.equals(value.format()) || value.npc().isPresent()) throw new IllegalArgumentException("Unknown growth row");
            return new Stored(value.version(), GrowthSnapshots.decode(creature, value.payload()));
        }), codecs);
    }

    public CompletableFuture<Stored> apply(UUID operationId, UUID actor, UUID creature, Version expected, Authority authority,
                                           GrowthProgress rules, Step step) {
        var key = key(creature);
        if (!creature.equals(authority.key().id()) || key.equals(authority.key())
                || authority.version().activationEpoch() < expected.activationEpoch()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid growth authority fence"));
        }
        var request = GrowthSnapshots.bytes(List.of(creature, expected, authority, canonical(step)));
        var operation = new OperationKey(operationId, actor, APPLY, request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return CompletableFuture.completedFuture(replay(creature, prior.orElseThrow()));
            return load(creature).thenComposeAsync(row -> {
                var existing = row.orElseThrow();
                if (!expected.equals(existing.version())) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return commit(operation, creature, existing, authority, GrowthClock.apply(rules, existing.checkpoint(), step));
            }, codecs);
        }, codecs).exceptionallyCompose(failure -> ledger.lookup(operation).thenComposeAsync(found ->
                found.isPresent() ? CompletableFuture.completedFuture(replay(creature, found.orElseThrow()))
                        : CompletableFuture.failedFuture(failure), codecs));
    }

    private CompletableFuture<Stored> commit(OperationKey operation, UUID creature, Stored before, Authority authority,
                                              Checkpoint result) {
        var bytes = GrowthSnapshots.encode(creature, result);
        var version = new Version(Math.incrementExact(before.version().revision()), authority.version().activationEpoch());
        var change = change(creature, before.version(), version.activationEpoch(), bytes);
        var from = before.checkpoint().growth().stage();
        var to = result.growth().stage();
        // A pet that crosses two boundaries during one absence only needs its final representation projected.
        var events = from == to ? List.<Event>of() : List.of(new Event(operation.id(), STAGE_CHANGED, EVENT_FORMAT,
                GrowthSnapshots.bytes(new StageChange(creature, from, to, version))));
        return ledger.commit(new Commit(operation, List.of(change), events, bytes, Map.of(authority.key(), authority.version())))
                .thenApplyAsync(receipt -> replay(creature, receipt), codecs);
    }

    private static Stored replay(UUID creature, Receipt receipt) {
        return new Stored(Objects.requireNonNull(receipt.versions().get(key(creature))),
                GrowthSnapshots.decode(creature, receipt.result()));
    }

    private static List<?> canonical(Step step) {
        return switch (step) {
            case GrowthClock.Played played -> List.of("played", played.through().toString(), played.active().toString());
            case GrowthClock.Leave ignored -> List.of("leave");
            case GrowthClock.Return returned -> List.of("return", returned.through().toString());
        };
    }

    static Change change(UUID creature, Version expected, long epoch, ImmutableBytes payload) {
        return new Change(key(creature), Optional.of(expected), epoch, FORMAT, payload, Optional.empty());
    }

    static Key key(UUID creature) { return new Key(FORMAT.id(), creature); }
}
