package dev.ifelse.zirion.genesis.persistence.progression;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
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
import dev.ifelse.zirion.genesis.core.progression.TrainingProgress;
import dev.ifelse.zirion.genesis.persistence.progression.GrowthRepository.Authority;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Adventure;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Applied;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.ClaimTrail;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Confirmed;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Mission;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Repeated;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository.Result;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import static dev.ifelse.zirion.genesis.core.progression.TrainingRules.Action.AUTHORIZED_DELIVERY;
import static dev.ifelse.zirion.genesis.core.progression.TrainingRules.FIRST_TRAIL;
import static org.junit.jupiter.api.Assertions.*;

class TrainingRepositoryTest {
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(TrainingRepositoryTest.class.getClassLoader());
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Instant START = Instant.parse("2026-12-12T10:00:00Z");
    private static final RulesetVersion CREATURE = new RulesetVersion(ContentId.parse("test:creature"), 1);
    private static final ImmutableBytes LIFECYCLE = new ImmutableBytes(new byte[]{1});
    private final UUID store = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final GrowthProgress growthRules = new GrowthProgress(BUNDLE.gameplayRules().growth(),
            BUNDLE.defaults().growth(), BUNDLE.defaults().nursery());
    private final TrainingProgress trainingRules = new TrainingProgress(BUNDLE.gameplayRules().training(),
            BUNDLE.defaults().experience(), BUNDLE.defaults().progression());
    @TempDir Path directory;

    @Test void pendingFirstTrailSurvivesRestartAndOnlyOneJuvenileCanClaimIt() {
        var file = directory.resolve("trail.sqlite");
        var ledger = create(file);
        var recorded = UUID.randomUUID();
        UUID first;
        UUID second;
        try {
            var growth = growth(ledger);
            first = juvenile(ledger, growth);
            second = juvenile(ledger, growth);
            var infant = birth(ledger);
            var repo = repo(ledger, growth);
            repo.rememberFirstTrail(recorded, actor).join();
            repo.rememberFirstTrail(recorded, actor).join();
            assertThrows(CompletionException.class, () -> confirm(repo, growth, infant, new ClaimTrail()).join());
        } finally {
            ledger.closeAsync().join();
        }
        var reopened = SqliteLedger.open(file, store, BUNDLE.defaults().storage().sqlite(), TIMEOUT).join();
        try {
            var growth = growth(reopened);
            var repo = repo(reopened, growth);
            var a = confirm(repo, growth, first, new ClaimTrail());
            var b = confirm(repo, growth, second, new ClaimTrail());
            var success = Stream.of(a, b).map(future -> future.handle((value, error) -> Optional.ofNullable(value)).join())
                    .flatMap(Optional::stream).toList();
            assertEquals(List.of(new Applied(50, 50, 3)), success);
            assertEquals(50, repo.load(first).join().xp() + repo.load(second).join().xp());
            assertEquals(3, growth.load(first).join().orElseThrow().checkpoint().growth().bond()
                    + growth.load(second).join().orElseThrow().checkpoint().growth().bond());
            assertThrows(CompletionException.class, () -> repo.rememberFirstTrail(UUID.randomUUID(), actor).join());
            assertThrows(CompletionException.class, () -> confirm(repo, growth, second, new Mission(FIRST_TRAIL)).join());
        } finally {
            reopened.closeAsync().join();
        }
    }

    @Test void verifiedEventsReplayWithoutIncreasingXpBondOrNoveltyTwice() {
        var ledger = create(directory.resolve("training.sqlite"));
        try {
            var growth = growth(ledger);
            var creature = juvenile(ledger, growth);
            var repo = repo(ledger, growth);
            var mission = new Mission(ContentId.parse("genesis:route_landmarks"));
            var event = UUID.randomUUID();
            var grant = repo.confirm(event, actor, evidence(growth, creature, mission), trainingRules).join();
            assertEquals(new Applied(65, 65, 3), grant);
            assertEquals(grant, repo.confirm(event, actor, evidence(growth, creature, mission), trainingRules).join());
            assertThrows(CompletionException.class, () -> confirm(repo, growth, creature, mission).join());
            assertThrows(CompletionException.class, () -> repo.confirm(event, actor,
                    evidence(growth, creature, new Adventure(ContentId.parse("test:route"))), trainingRules).join());

            var route = UUID.randomUUID();
            var time = START.plus(Duration.ofMinutes(20));
            var delivery = new Repeated(AUTHORIZED_DELIVERY, route, time);
            var deliveryEvent = UUID.randomUUID();
            var delivered = repo.confirm(deliveryEvent, actor, evidence(growth, creature, delivery), trainingRules).join();
            assertEquals(new Applied(90, 25, 3), delivered);
            assertEquals(delivered, repo.confirm(deliveryEvent, actor, evidence(growth, creature, delivery), trainingRules).join());
            assertEquals(10, confirm(repo, growth, creature, delivery).join().earnedXp());
            var differentRoute = new Repeated(AUTHORIZED_DELIVERY, UUID.randomUUID(), time);
            assertEquals(25, confirm(repo, growth, creature, differentRoute).join().earnedXp());
            var adventure = new Adventure(ContentId.parse("test:route"));
            assertEquals(new Applied(125, 0, 5), confirm(repo, growth, creature, adventure).join());
            assertEquals(List.of("test:route"), repo.load(creature).join().achievements());
            var state = growth.load(creature).join().orElseThrow();
            growth.apply(UUID.randomUUID(), actor, creature, state.version(), authority(creature), growthRules, new GrowthClock.Leave()).join();
            assertThrows(CompletionException.class, () -> confirm(repo, growth, creature, delivery).join());
            assertEquals(125, repo.load(creature).join().xp());
        } finally {
            ledger.closeAsync().join();
        }
    }

    private UUID juvenile(StateLedger ledger, GrowthRepository growth) {
        var creature = birth(ledger);
        var initial = growth.load(creature).join().orElseThrow();
        var waiting = growth.apply(UUID.randomUUID(), actor, creature, initial.version(), authority(creature),
                growthRules, new GrowthClock.Leave()).join();
        growth.apply(UUID.randomUUID(), actor, creature, waiting.version(), authority(creature), growthRules,
                new GrowthClock.Return(START.plus(Duration.ofMinutes(20)))).join();
        return creature;
    }

    private UUID birth(StateLedger ledger) {
        var creature = UUID.randomUUID();
        var lifecycle = new Change(authority(creature).key(), Optional.empty(), 0, CREATURE, LIFECYCLE, Optional.empty());
        var operation = new OperationKey(UUID.randomUUID(), actor, CREATURE.id(), LIFECYCLE);
        ledger.commit(new Commit(operation, List.of(lifecycle, GrowthRepository.birth(creature, START, 0, growthRules)),
                List.of(), LIFECYCLE)).join();
        return creature;
    }

    private CompletableFuture<Applied> confirm(TrainingRepository repo, GrowthRepository growth, UUID creature, Result result) {
        return repo.confirm(UUID.randomUUID(), actor, evidence(growth, creature, result), trainingRules);
    }

    private static Confirmed evidence(GrowthRepository growth, UUID creature, Result result) {
        return new Confirmed(creature, growth.load(creature).join().orElseThrow().version(), authority(creature), result, List.of());
    }

    private SqliteLedger create(Path file) {
        return SqliteLedger.create(file, store, BUNDLE.defaults().storage().sqlite(), TIMEOUT).join();
    }

    private static Authority authority(UUID creature) {
        return new Authority(new Key(CREATURE.id(), creature), new Version(0, 0));
    }

    private static GrowthRepository growth(StateLedger ledger) {
        return new GrowthRepository(ledger, Runnable::run);
    }

    private static TrainingRepository repo(StateLedger ledger, GrowthRepository growth) {
        return new TrainingRepository(ledger, growth, Runnable::run);
    }
}
