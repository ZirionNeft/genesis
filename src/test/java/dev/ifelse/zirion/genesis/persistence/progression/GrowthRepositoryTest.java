package dev.ifelse.zirion.genesis.persistence.progression;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Needs;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.INFANT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.JUVENILE;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.GENTLE_PLAY;
import static org.junit.jupiter.api.Assertions.*;

class GrowthRepositoryTest {
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(GrowthRepositoryTest.class.getClassLoader());
    private static final Instant BIRTH = Instant.parse("2026-12-12T10:00:00Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final RulesetVersion CREATURE_RECORD = new RulesetVersion(ContentId.parse("test:creature"), 1);
    private static final ImmutableBytes CONTENT = new ImmutableBytes(new byte[]{1});

    private final UUID store = UUID.randomUUID();
    private final UUID creature = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final Key creatureKey = new Key(CREATURE_RECORD.id(), creature);
    private final GrowthProgress rules = rules();

    enum Backend { SQLITE, NATIVE }
    @TempDir Path directory;

    @ParameterizedTest @EnumSource(Backend.class)
    void returnUsesOneOfflineBudgetAfterRestartAndReplaysOneStageChange(Backend backend) throws IOException {
        var ledger = open(backend, true);
        GrowthRepository.Stored absent;
        try {
            birth(ledger);
            var repo = repo(ledger);
            var born = repo.load(creature).join().orElseThrow();
            absent = advance(repo, born, authority(), new GrowthClock.Leave());
        } finally {
            ledger.closeAsync().join();
        }

        var reopened = open(backend, false);
        try {
            var repo = repo(reopened);
            assertEquals(absent, repo.load(creature).join().orElseThrow());
            var operation = UUID.randomUUID();
            var step = new GrowthClock.Return(BIRTH.plus(Duration.ofDays(1)));
            var a = repo.apply(operation, owner, creature, absent.version(), authority(), rules, step);
            var b = repo.apply(operation, owner, creature, absent.version(), authority(), rules, step);
            var returned = a.join();
            assertEquals(returned, b.join());
            assertEquals(JUVENILE, returned.checkpoint().growth().stage());
            assertEquals(rules.advanceOffline(rules.start(INFANT), Duration.ofMinutes(20)), returned.checkpoint().growth());
            assertEquals(step.through(), returned.checkpoint().through());
            assertFalse(returned.checkpoint().absent());
            assertThrows(CompletionException.class, () -> advance(repo, returned, authority(), step));
            assertEquals(returned, repo.load(creature).join().orElseThrow());
            var pending = reopened.pendingAfter(0, Set.of(GrowthRepository.STAGE_CHANGED), 10).join();
            assertEquals(1, pending.size());
            assertEquals(operation, pending.getFirst().operationId());
        } finally {
            reopened.closeAsync().join();
        }
    }

    @ParameterizedTest @EnumSource(Backend.class)
    void activeIntervalsRejectOverlapAndAreFencedByLifecycleChanges(Backend backend) throws IOException {
        var ledger = open(backend, true);
        try {
            birth(ledger);
            var repo = repo(ledger);
            var born = repo.load(creature).join().orElseThrow();
            var first = advance(repo, born, authority(), new GrowthClock.Played(BIRTH.plusSeconds(900), Duration.ofMinutes(10)));
            assertEquals(new Needs(62, 64, 65), first.checkpoint().growth().needs());
            var overlap = new GrowthClock.Played(BIRTH.plusSeconds(901), Duration.ofSeconds(2));
            assertThrows(CompletionException.class, () -> advance(repo, first, authority(), overlap));
            assertThrows(CompletionException.class, () -> advance(repo, first, authority(),
                    new GrowthClock.Played(BIRTH, Duration.ZERO)));
            var nextLifecycle = new Change(creatureKey, Optional.of(authority().version()), 1, CREATURE_RECORD, CONTENT, Optional.empty());
            ledger.commit(transaction(List.of(nextLifecycle))).join();
            var secondInterval = new GrowthClock.Played(BIRTH.plusSeconds(1200), Duration.ofMinutes(5));
            assertThrows(CompletionException.class, () -> advance(repo, first, authority(), secondInterval));
            assertEquals(first, repo.load(creature).join().orElseThrow());
            var newAuthority = new GrowthRepository.Authority(creatureKey, new Version(1, 1));
            var next = advance(repo, first, newAuthority, secondInterval);
            assertEquals(1, next.version().activationEpoch());
            assertEquals(Duration.ofMinutes(5), next.checkpoint().growth().activeSinceDecay());
        } finally {
            ledger.closeAsync().join();
        }
    }

    @Test void snapshotRoundTripsPreciseWorkAndCareAndRejectsAnotherCreature() {
        var progressed = rules.advanceActive(rules.start(INFANT), Duration.ofNanos(7));
        var cared = assertInstanceOf(GrowthProgress.Applied.class, rules.care(progressed, GENTLE_PLAY, BIRTH));
        var checkpoint = new GrowthClock.Checkpoint(cared.state(), BIRTH.plusNanos(7), true);
        var encoded = GrowthSnapshots.encode(creature, checkpoint);
        assertEquals(checkpoint, GrowthSnapshots.decode(creature, encoded));
        assertThrows(IllegalArgumentException.class, () -> GrowthSnapshots.decode(UUID.randomUUID(), encoded));
        var damaged = new String(encoded.copy(), StandardCharsets.UTF_8).replace("\"work\":20.37", "\"work\":1E-2000000000");
        assertThrows(IllegalArgumentException.class, () ->
                GrowthSnapshots.decode(creature, new ImmutableBytes(damaged.getBytes(StandardCharsets.UTF_8))));
    }

    private StateLedger open(Backend backend, boolean create) throws IOException {
        var path = directory.resolve("growth");
        return switch (backend) {
            case SQLITE -> (create ? SqliteLedger.create(path, store, BUNDLE.defaults().storage().sqlite(), TIMEOUT)
                    : SqliteLedger.open(path, store, BUNDLE.defaults().storage().sqlite(), TIMEOUT)).join();
            case NATIVE -> create ? HytaleLedger.create(path, store) : HytaleLedger.open(path, store);
        };
    }

    private void birth(StateLedger ledger) {
        var authority = new Change(creatureKey, Optional.empty(), 0, CREATURE_RECORD, CONTENT, Optional.empty());
        ledger.commit(transaction(List.of(authority, GrowthRepository.birth(creature, BIRTH, 0, rules)))).join();
    }

    private Commit transaction(List<Change> writes) {
        return new Commit(new OperationKey(UUID.randomUUID(), owner, CREATURE_RECORD.id(), CONTENT), writes, List.of(), CONTENT);
    }

    private GrowthRepository.Authority authority() {
        return new GrowthRepository.Authority(creatureKey, new Version(0, 0));
    }

    private GrowthRepository.Stored advance(GrowthRepository repo, GrowthRepository.Stored before,
                                            GrowthRepository.Authority authority, GrowthClock.Step step) {
        return repo.apply(UUID.randomUUID(), owner, creature, before.version(), authority, rules, step).join();
    }

    private static GrowthRepository repo(StateLedger ledger) {
        return new GrowthRepository(ledger, Runnable::run);
    }

    private static GrowthProgress rules() {
        var policy = BUNDLE.defaults().growth();
        var capped = new ServerConfig.Growth(policy.enabled(), policy.infantDurationMinutes(), policy.juvenileDurationMinutes(),
                policy.maxGrowthSpeedBonus(), policy.welfareSpeedFloor(), policy.allowOfflineGrowth(), 20,
                policy.offlineStages(), policy.allowNeglectDeath());
        return new GrowthProgress(BUNDLE.gameplayRules().growth(), capped, BUNDLE.defaults().nursery());
    }
}
