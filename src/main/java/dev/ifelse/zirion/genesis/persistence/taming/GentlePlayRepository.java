package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules.GentlePlay;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

/** Persistent gentle_play state for the adult pets currently represented by adopted candidates. */
public final class GentlePlayRepository {
    private static final ContentId ACTION = ContentId.parse("genesis:gentle_play");
    private static final RulesetVersion FORMAT = new RulesetVersion(ACTION, 1);
    private static final int STATE = 0x47504c59;
    private static final int CREDIT = 0x47504352;

    public record Session(UUID id, UUID actor, UUID creature, Version control, Map<Key, Version> guards, GentlePlay rules) {
        public Session { guards = Map.copyOf(guards); }
    }
    public record Start(Session session, Duration cooldown) {}
    public record Progress(int comfort, int bond, boolean finished) {}

    private record Care(int comfort, int bond, int firstCredits, UUID session, int credits, Instant availableAt) {
        private Care {
            if (comfort < 0 || comfort > 100 || bond < 0 || bond > 100 || firstCredits < 0 || firstCredits > 100
                    || credits < 0 || credits > 100) throw new IllegalArgumentException("Invalid gentle play state");
        }

        static Care initial(GentlePlay rules) {
            return new Care(rules.initialComfort(), 0, 0, new UUID(0, 0), 0, Instant.MIN);
        }

        boolean admits(Session next, int credit, Instant now) {
            if (credit == 1) return !session.equals(next.id()) && !now.isBefore(availableAt);
            return session.equals(next.id()) && credits == credit - 1 && now.isBefore(availableAt);
        }

        Care apply(Session next, int credit, Instant now) {
            var rules = next.rules();
            int previous = Math.min(firstCredits, rules.comfort());
            int first = Math.min(previous + 1, rules.comfort());
            int bonus = first * rules.bond() / rules.comfort() - previous * rules.bond() / rules.comfort();
            return new Care(Math.min(100, comfort + 1), Math.min(100, bond + bonus), first, next.id(), credit,
                    credit == 1 ? now.plus(rules.cooldown()) : availableAt);
        }
    }

    private final StateLedger ledger;
    private final TamingRepository taming;
    private final Executor codecs;
    private final Clock clock;

    public GentlePlayRepository(StateLedger ledger, TamingRepository taming, Executor codecs, Clock clock) {
        this.ledger = ledger;
        this.taming = taming;
        this.codecs = codecs;
        this.clock = clock;
    }

    public CompletableFuture<Start> prepare(NpcIdentity npc, UUID actor, Version expected, GentlePlay rules) {
        return taming.loadNpcControlState(npc).thenCombineAsync(taming.findCandidate(npc), (stored, candidate) -> {
            var state = stored.filter(value -> value.version().equals(expected)).orElseThrow();
            var found = candidate.filter(value -> value.snapshot().extensions().isEmpty()).orElseThrow();
            var creature = found.snapshot().candidate().candidateId();
            var guards = new HashMap<>(TamingRepository.ownerPrecondition(state, actor));
            guards.put(TamingRepository.candidateKey(creature), found.version());
            return new Session(UUID.randomUUID(), actor, creature, expected, guards, rules);
        }, codecs).thenCompose(session -> ledger.read(key(session)).thenApplyAsync(row -> {
            var remaining = Duration.between(clock.instant(), read(row, rules).availableAt());
            return new Start(session, remaining.isNegative() ? Duration.ZERO : remaining);
        }, codecs));
    }

    public CompletableFuture<Optional<Progress>> credit(Session session, int index) {
        if (index <= 0 || index > session.rules().comfort()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid gentle play credit index"));
        }
        var request = SnapshotBinary.encode(CREDIT, out -> {
            out.uuid(session.creature()); out.uuid(session.id()); out.writeInt(index);
        });
        var operation = new OperationKey(UUID.nameUUIDFromBytes(request.copy()), session.actor(), ACTION, request);
        return ledger.lookup(operation).thenComposeAsync(found -> {
            if (found.isPresent()) return CompletableFuture.completedFuture(Optional.of(progress(found.orElseThrow(), session)));
            return ledger.read(key(session)).thenComposeAsync(row -> commit(session, index, operation, row), codecs);
        }, codecs);
    }

    private CompletableFuture<Optional<Progress>> commit(Session session, int index, OperationKey operation, Optional<Row> row) {
        var current = read(row, session.rules());
        var now = clock.instant();
        if (!current.admits(session, index, now)) return CompletableFuture.completedFuture(Optional.empty());
        var next = current.apply(session, index, now);
        var bytes = SnapshotBinary.encode(STATE, out -> {
            out.writeInt(next.comfort()); out.writeInt(next.bond()); out.writeInt(next.firstCredits());
            out.uuid(next.session()); out.writeInt(next.credits()); out.instant(next.availableAt());
        });
        var change = new Change(key(session), row.map(Row::version), session.control().activationEpoch(), FORMAT, bytes, Optional.empty());
        return ledger.commit(new Commit(operation, List.of(change), List.of(), bytes, session.guards()))
                .thenApplyAsync(receipt -> Optional.of(progress(receipt, session)), codecs);
    }

    private static Progress progress(Receipt receipt, Session session) {
        var state = decode(receipt.result());
        return new Progress(state.comfort(), state.bond(), state.credits() == session.rules().comfort());
    }

    private static Key key(Session session) { return new Key(ACTION, session.creature()); }

    private static Care read(Optional<Row> row, GentlePlay rules) {
        return row.map(value -> {
            if (!value.format().equals(FORMAT) || value.npc().isPresent()) throw new IllegalArgumentException("Unknown gentle play format");
            return decode(value.payload());
        }).orElseGet(() -> Care.initial(rules));
    }

    private static Care decode(ImmutableBytes bytes) {
        return SnapshotBinary.decode(bytes, STATE, in ->
                new Care(in.readInt(), in.readInt(), in.readInt(), in.uuid(), in.readInt(), in.instant()));
    }
}
