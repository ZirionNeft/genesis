package dev.ifelse.zirion.genesis.persistence.breeding;

import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.config.ConfigLoader;
import dev.ifelse.zirion.genesis.core.breeding.GenerationSeed;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingAdmission;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingContext;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingWorkflow;
import dev.ifelse.zirion.genesis.core.breeding.v2.Harmony;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisCodeCodec;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import static dev.ifelse.zirion.genesis.core.breeding.v2.BreedingAdmission.Age.*;
import static dev.ifelse.zirion.genesis.core.breeding.v2.BreedingWorkflow.Mode.*;
import static dev.ifelse.zirion.genesis.persistence.breeding.BreedingRepository.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class BreedingRepositoryTest {
    private static final ClassLoader RESOURCES = BreedingRepositoryTest.class.getClassLoader();
    private static final dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle BUNDLE = new CatalogLoader().loadBundled(RESOURCES);
    private static final BreedingContext CONTEXT = new BreedingContext(0, BUNDLE.defaults(), BUNDLE);
    private static final UUID ACTOR = UUID.randomUUID();
    private static final UUID STORE = UUID.randomUUID();
    private static final Instant START = Instant.parse("2026-11-30T12:00:00Z");
    private static final Harmony.Environment ENVIRONMENT = new Harmony.Environment(true, false, true, true);
    private static final Harmony.Puzzle PUZZLE = new Harmony.Puzzle(ENVIRONMENT, ContentId.parse("test:calm"),
            ContentId.parse("test:curious"), Harmony.Interaction.SPEAK_SOFTLY,
            List.of(Harmony.Symbol.LEAF, Harmony.Symbol.PAW, Harmony.Symbol.MOON));
    private static final GenerationSeed FAILURE_SEED = new GenerationSeed(LongStream.range(0, 1_000)
            .filter(seed -> new Random(new GenerationSeed(seed).forStream(GenerationSeed.Stream.ATTEMPT)).nextDouble() > .98)
            .findFirst().orElseThrow());
    private static final GenerationSeed SUCCESS_SEED = new GenerationSeed(LongStream.range(0, 1_000)
            .filter(seed -> new Random(new GenerationSeed(seed).forStream(GenerationSeed.Stream.ATTEMPT)).nextDouble() < .2)
            .findFirst().orElseThrow());

    enum Backend { SQLITE, HYTALE }

    @TempDir Path directory;

    @Test void admissionChecksBothParentsAndAutoUnlockWithoutDrawing() {
        var session = UUID.randomUUID();
        var a = parent();
        var b = parent();
        var allowed = evidence(session, a, b, 3);
        assertEquals(BreedingAdmission.Result.ALLOWED, BreedingAdmission.check(CONTEXT, ACTOR, session, allowed, AUTO));
        assertEquals(BreedingAdmission.Result.ALLOWED, BreedingAdmission.check(CONTEXT, ACTOR, session, evidence(session, a, b, 0), MANUAL));
        assertEquals(BreedingAdmission.Result.AUTO_LOCKED, BreedingAdmission.check(CONTEXT, ACTOR, session, evidence(session, a, b, 2), AUTO));
        var off = config("manualMinigameEnabled", false);
        assertEquals(BreedingAdmission.Result.ALLOWED, BreedingAdmission.check(off, ACTOR, session, evidence(session, a, b, 0), AUTO));
        assertEquals(BreedingAdmission.Result.MANUAL_DISABLED, BreedingAdmission.check(off, ACTOR, session, allowed, MANUAL));
        assertEquals(BreedingAdmission.Result.AUTO_DISABLED, BreedingAdmission.check(config("autoBreedingEnabled", false), ACTOR, session, allowed, AUTO));
        assertEquals(BreedingAdmission.Result.DISABLED, BreedingAdmission.check(config("enabled", false), ACTOR, session, allowed, MANUAL));
        assertEquals(BreedingAdmission.Result.CONSENT, BreedingAdmission.check(CONTEXT, UUID.randomUUID(), session, allowed, MANUAL));
        assertEquals(BreedingAdmission.Result.SAME_PARENT, BreedingAdmission.check(CONTEXT, ACTOR, session, evidence(session, a, a, 0), MANUAL));
        var cross = new BreedingWorkflow.Parent(UUID.randomUUID(), b.form(), new dev.ifelse.zirion.genesis.core.genetics.v2.Genome(
                b.genome().geneSchema(), ContentId.parse("test:other_family"), b.genome().genes()), List.of());
        assertEquals(BreedingAdmission.Result.FAMILY, BreedingAdmission.check(CONTEXT, ACTOR, session, evidence(session, a, cross, 0), MANUAL));
        var forgedForm = new BreedingWorkflow.Parent(UUID.randomUUID(), new dev.ifelse.zirion.genesis.core.content.v2.FormIdentity(
                b.form().hybridGraph(), ContentId.parse("test:unknown")),
                b.genome(), List.of());
        assertEquals(BreedingAdmission.Result.GENETICS, BreedingAdmission.check(CONTEXT, ACTOR, session, evidence(session, a, forgedForm, 0), MANUAL));

        var first = allowed.first();
        var proof = allowed.second().consent();
        for (var childAge : List.of(INFANT, JUVENILE, UNKNOWN)) {
            check(session, first, new BreedingAdmission.Parent(b, childAge, true, 40, false, proof), 12, true, BreedingAdmission.Result.AGE);
        }
        check(session, first, new BreedingAdmission.Parent(b, ADULT, false, 40, false, proof), 12, true, BreedingAdmission.Result.HEALTH);
        check(session, first, new BreedingAdmission.Parent(b, ADULT, true, 40, true, proof), 12, true, BreedingAdmission.Result.HEALTH);
        check(session, first, new BreedingAdmission.Parent(b, ADULT, true, 39, false, proof), 12, true, BreedingAdmission.Result.WELFARE);
        check(session, first, new BreedingAdmission.Parent(b, VETERAN, true, 40, false, null), 12, true, BreedingAdmission.Result.CONSENT);
        check(session, first, allowed.second(), Math.nextUp(12.0), true, BreedingAdmission.Result.DISTANCE);
        check(session, first, allowed.second(), 12, false, BreedingAdmission.Result.ENCLOSURE);
        assertEquals(BreedingAdmission.Result.ENCLOSURE, BreedingAdmission.check(CONTEXT, ACTOR, session,
                new BreedingAdmission.Evidence(first, allowed.second(), 12, true, new Harmony.Environment(true, true, true, false), 3), MANUAL));
    }

    @Test void threeRoundsUseFrozenEnvironmentAndExactProbabilityAndCooldown() {
        var rules = BUNDLE.gameplayRules().breeding();
        assertEquals(75, PUZZLE.environment().score(rules));
        assertEquals(100, Harmony.roundScore(rules, PUZZLE, 1, new Harmony.HabitatAnswer(Harmony.Habitat.FOOD_AND_WATER)));
        assertEquals(50, Harmony.roundScore(rules, PUZZLE, 1, new Harmony.HabitatAnswer(Harmony.Habitat.SHELTER)));
        assertEquals(0, Harmony.roundScore(rules, PUZZLE, 1, new Harmony.HabitatAnswer(Harmony.Habitat.UNRELATED)));
        assertEquals(100, Harmony.roundScore(rules, PUZZLE, 2, new Harmony.SignalAnswer(Harmony.Interaction.SPEAK_SOFTLY)));
        assertEquals(50, Harmony.roundScore(rules, PUZZLE, 2, new Harmony.SignalAnswer(Harmony.Interaction.WATCH)));
        assertEquals(0, Harmony.roundScore(rules, PUZZLE, 2, new Harmony.SignalAnswer(Harmony.Interaction.FORCE_CONTACT)));
        assertEquals(100, Harmony.roundScore(rules, PUZZLE, 3, new Harmony.RhythmAnswer(PUZZLE.rhythm())));
        assertEquals(50, Harmony.roundScore(rules, PUZZLE, 3, new Harmony.RhythmAnswer(List.of(Harmony.Symbol.LEAF, Harmony.Symbol.PAW, Harmony.Symbol.PAW))));
        assertEquals(0, Harmony.roundScore(rules, PUZZLE, 3, new Harmony.RhythmAnswer(List.of(Harmony.Symbol.PAW, Harmony.Symbol.MOON, Harmony.Symbol.LEAF))));
        assertThrows(IllegalArgumentException.class, () -> Harmony.roundScore(rules, PUZZLE, 2, new Harmony.RhythmAnswer(PUZZLE.rhythm())));
        assertEquals(83, Harmony.total(List.of(100, 100, 50)));
        assertEquals(67, Harmony.total(List.of(100, 50, 50)));
        assertEquals(0, chance(false, 100, 100, true).probability().compareTo(new BigDecimal("0.8855")));
        assertEquals(0, chance(true, 100, 100, true).probability().compareTo(new BigDecimal("0.95")));
        assertEquals(Duration.ofMinutes(9), chance(true, 100, 100, true).cooldown());
        assertEquals(Duration.ofMinutes(10), chance(true, 100, 79, true).cooldown());
        assertEquals(0, chance(false, 100, 0, false).probability().compareTo(new BigDecimal("0.77")));
        assertEquals(Duration.ofMinutes(10), chance(true, 100, 0, false).cooldown());
    }

    @ParameterizedTest @EnumSource(Backend.class)
    void reservationsAndRoundsReplayAcrossRestartAndCannotChangeModeOrSeed(Backend backend) throws java.io.IOException {
        var clock = new TestClock();
        var session = UUID.randomUUID();
        var a = parent();
        var b = parent();
        var draws = new AtomicInteger();
        Supplier<GenerationSeed> seed = () -> { draws.incrementAndGet(); return FAILURE_SEED; };
        var start = create(backend);
        BreedingRepository.StoredSession paused;
        var roundId = UUID.randomUUID();
        try {
            var repository = repo(start, clock);
            var first = repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), MANUAL, false, PUZZLE, seed, Map.of());
            var duplicate = repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), MANUAL, false, PUZZLE, seed, Map.of());
            var initial = first.join();
            assertEquals(initial, duplicate.join());
            assertEquals(new Harmony.HabitatView(ENVIRONMENT, 75), initial.session().nextRound());
            assertEquals(1, draws.get());
            var rejected = failed(() -> repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), AUTO,
                    false, PUZZLE, seed, Map.of()).join());
            assertEquals(LedgerConflict.Reason.OPERATION_ID_COLLISION, assertInstanceOf(LedgerConflict.class, rejected).reason());
            assertThrows(CompletionException.class, () -> repository.load(session, UUID.randomUUID()).join());
            var firstRound = repository.answer(roundId, session, ACTOR, initial.version(), 1,
                    new Harmony.HabitatAnswer(Harmony.Habitat.FOOD_AND_WATER)).join();
            assertEquals(List.of(100), firstRound.session().rounds());
            assertEquals(new Harmony.SignalView(PUZZLE.firstSignal(), PUZZLE.secondSignal()), firstRound.session().nextRound());
            assertThrows(CompletionException.class, () -> repository.answer(UUID.randomUUID(), session, ACTOR,
                    firstRound.version(), 3, new Harmony.RhythmAnswer(PUZZLE.rhythm())).join());
            assertThrows(CompletionException.class, () -> repository.answer(roundId, session, ACTOR, initial.version(),
                    1, new Harmony.HabitatAnswer(Harmony.Habitat.SHELTER)).join());
            paused = repository.pause(UUID.randomUUID(), session, ACTOR, firstRound.version()).join();
            assertEquals(PAUSED, paused.session().stage());
        } finally { start.closeAsync().join(); }

        var reopened = reopen(backend);
        try {
            clock.add(Duration.ofSeconds(119));
            var repository = repo(reopened, clock);
            assertEquals(paused, repository.load(session, ACTOR).join().orElseThrow());
            var initial = repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), MANUAL,
                    false, PUZZLE, seed, Map.of()).join();
            assertEquals(1, draws.get());
            var oldRound = repository.answer(roundId, session, ACTOR, initial.version(), 1,
                    new Harmony.HabitatAnswer(Harmony.Habitat.FOOD_AND_WATER)).join();
            assertEquals(List.of(100), oldRound.session().rounds());
            var active = repository.resume(UUID.randomUUID(), session, ACTOR, paused.version()).join();
            var second = repository.answer(UUID.randomUUID(), session, ACTOR, active.version(), 2,
                    new Harmony.SignalAnswer(Harmony.Interaction.SPEAK_SOFTLY)).join();
            assertEquals(new Harmony.RhythmView(PUZZLE.rhythm()), second.session().nextRound());
            var wonScore = repository.answer(UUID.randomUUID(), session, ACTOR, second.version(), 3,
                    new Harmony.RhythmAnswer(PUZZLE.rhythm())).join();
            assertEquals(READY, wonScore.session().stage());
            assertEquals(100, wonScore.session().score());
            assertEquals(FAILURE_SEED, wonScore.session().generationSeed());
            assertFalse(wonScore.session().succeeds());
            var failureId = UUID.randomUUID();
            var failed = repository.settleFailure(failureId, session, ACTOR, wonScore.version()).join();
            assertEquals(FAILED, failed.session().stage());
            assertEquals(failed, repository.settleFailure(failureId, session, ACTOR, wonScore.version()).join());
            var next = UUID.randomUUID();
            assertThrows(CompletionException.class, () -> reserve(repository, next, a, b, false, AUTO).join());
            clock.add(Duration.ofMinutes(9));
            var retry = reserve(repository, next, a, b, false, AUTO).join();
            assertEquals(failed.session().slot(), retry.session().slot());
            assertEquals(READY, retry.session().stage());
            assertEquals(0, retry.session().score());
        } finally { reopened.closeAsync().join(); }
    }

    @ParameterizedTest @EnumSource(Backend.class)
    void expirationUsesZeroWithoutReleasingWinningReservation(Backend backend) throws java.io.IOException {
        var clock = new TestClock();
        var ledger = create(backend);
        try {
            var repository = repo(ledger, clock);
            var a = parent();
            var b = parent();
            var session = UUID.randomUUID();
            var started = repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), MANUAL, false,
                    PUZZLE, () -> SUCCESS_SEED, Map.of()).join();
            var round = repository.answer(UUID.randomUUID(), session, ACTOR, started.version(), 1,
                    new Harmony.HabitatAnswer(Harmony.Habitat.FOOD_AND_WATER)).join();
            var paused = repository.pause(UUID.randomUUID(), session, ACTOR, round.version()).join();
            assertThrows(CompletionException.class, () -> repository.expire(UUID.randomUUID(), session, ACTOR, paused.version()).join());
            clock.add(Duration.ofSeconds(120));
            assertThrows(CompletionException.class, () -> repository.resume(UUID.randomUUID(), session, ACTOR, paused.version()).join());
            var resolved = repository.expire(UUID.randomUUID(), session, ACTOR, paused.version()).join();
            assertEquals(List.of(100), resolved.session().rounds());
            assertEquals(0, resolved.session().score());
            assertEquals(READY, resolved.session().stage());
            assertTrue(resolved.session().succeeds());
            assertEquals(SUCCESS_SEED, resolved.session().generationSeed());
            assertThrows(CompletionException.class, () -> repository.settleFailure(UUID.randomUUID(), session, ACTOR, resolved.version()).join());
            assertThrows(CompletionException.class, () -> reserve(repository, UUID.randomUUID(), a, parent(), false, MANUAL).join());
            assertEquals(1, reserve(repository, UUID.randomUUID(), parent(), parent(), false, AUTO).join().session().slot());
        } finally { ledger.closeAsync().join(); }
    }

    @ParameterizedTest @EnumSource(Backend.class)
    void concurrentSlotsAndParentsUseOneAtomicCasAndCapacityCanOnlyExtendToConfiguredLimit(Backend backend) throws java.io.IOException {
        var ledger = create(backend);
        try {
            var repository = repo(ledger, new TestClock());
            var a = parent();
            var b = parent();
            var fence = new Key(ContentId.parse("test:parent_fact"), a.creatureId());
            var attempt = UUID.randomUUID();
            assertInstanceOf(LedgerConflict.class, failed(() -> repository.reserve(attempt, ACTOR, CONTEXT,
                    evidence(attempt, a, b, 3), AUTO, false, PUZZLE, () -> FAILURE_SEED, Map.of(fence, new Version(0, 0))).join()));
            assertTrue(repository.load(attempt, ACTOR).join().isEmpty());

            var left = reserve(repository, UUID.randomUUID(), a, b, false, AUTO);
            var right = reserve(repository, UUID.randomUUID(), a, parent(), false, AUTO);
            var independent = reserve(repository, UUID.randomUUID(), parent(), parent(), false, AUTO);
            assertEquals(1, java.util.stream.Stream.of(left, right).map(task -> task.handle((value, failure) -> value).join())
                    .filter(java.util.Objects::nonNull).count());
            assertTrue(independent.join().session().slot() < 2);
            int basic = CONTEXT.config().lifeSparks().initialCradleCapacity();
            int upgraded = CONTEXT.config().lifeSparks().upgradedCradleCapacity();
            for (int i = 2; i < basic; i++) {
                assertEquals(i, reserve(repository, UUID.randomUUID(), parent(), parent(), false, AUTO).join().session().slot());
            }
            assertThrows(CompletionException.class, () -> reserve(repository, UUID.randomUUID(), parent(), parent(), false, AUTO).join());
            for (int i = basic; i < upgraded; i++) {
                assertEquals(i, reserve(repository, UUID.randomUUID(), parent(), parent(), true, AUTO).join().session().slot());
            }
            assertThrows(CompletionException.class, () -> reserve(repository, UUID.randomUUID(), parent(), parent(), true, AUTO).join());
        } finally { ledger.closeAsync().join(); }
    }

    private static Harmony.Quote chance(boolean sameForm, int environment, int score, boolean manual) {
        return Harmony.quote(CONTEXT.config().breeding(), sameForm, environment, score, manual);
    }

    private static void check(UUID session, BreedingAdmission.Parent a, BreedingAdmission.Parent b, double distance,
                              boolean enclosure, BreedingAdmission.Result expected) {
        assertEquals(expected, BreedingAdmission.check(CONTEXT, ACTOR, session,
                new BreedingAdmission.Evidence(a, b, distance, enclosure, ENVIRONMENT, 3), MANUAL));
    }

    private static Throwable failed(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(CompletionException.class, action).getCause();
    }

    private static BreedingContext config(String setting, boolean value) {
        var source = BUNDLE.documents().get("Genesis_GDD_v0.8_Server_Config.json");
        var json = JsonParser.parseString(new String(source.copy(), StandardCharsets.UTF_8)).getAsJsonObject();
        json.getAsJsonObject("breeding").addProperty(setting, value);
        return new BreedingContext(0, new ConfigLoader().load(new ByteArrayInputStream(json.toString().getBytes(StandardCharsets.UTF_8)), "breeding-test"), BUNDLE);
    }

    private static java.util.concurrent.CompletableFuture<BreedingRepository.StoredSession> reserve(BreedingRepository repository,
            UUID session, BreedingWorkflow.Parent a, BreedingWorkflow.Parent b, boolean upgraded, BreedingWorkflow.Mode mode) {
        return repository.reserve(session, ACTOR, CONTEXT, evidence(session, a, b, 3), mode, upgraded, PUZZLE,
                () -> FAILURE_SEED, Map.of());
    }

    private static BreedingAdmission.Evidence evidence(UUID session, BreedingWorkflow.Parent a, BreedingWorkflow.Parent b, int successes) {
        var consent = new BreedingAdmission.Consent(ACTOR, session);
        return new BreedingAdmission.Evidence(new BreedingAdmission.Parent(a, ADULT, true, 40, false, consent),
                new BreedingAdmission.Parent(b, VETERAN, true, 40, false, consent), 12, true, ENVIRONMENT, successes);
    }

    private static BreedingWorkflow.Parent parent() {
        try (var reader = new InputStreamReader(RESOURCES.getResourceAsStream("genesis-code-v2-vectors.json"), StandardCharsets.UTF_8)) {
            var code = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("cases").get(0).getAsJsonObject().get("code").getAsString();
            var blueprint = new GenesisCodeCodec(BUNDLE.defaults().genesisCode().limits()).decode(code);
            return new BreedingWorkflow.Parent(UUID.randomUUID(), blueprint.form(), blueprint.genome(), List.of());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private StateLedger create(Backend backend) throws java.io.IOException {
        if (backend == Backend.HYTALE) return HytaleLedger.create(directory.resolve(HytaleLedger.FILE), STORE);
        return SqliteLedger.create(directory.resolve("breeding.db"), STORE, BUNDLE.defaults().storage().sqlite(), Duration.ofSeconds(3)).join();
    }

    private StateLedger reopen(Backend backend) throws java.io.IOException {
        if (backend == Backend.HYTALE) return HytaleLedger.open(directory.resolve(HytaleLedger.FILE), STORE);
        return SqliteLedger.open(directory.resolve("breeding.db"), STORE, BUNDLE.defaults().storage().sqlite(), Duration.ofSeconds(3)).join();
    }

    private static BreedingRepository repo(StateLedger ledger, Clock clock) {
        return new BreedingRepository(ledger, ForkJoinPool.commonPool(), clock);
    }

    private static final class TestClock extends Clock {
        private Instant now = START;
        void add(Duration elapsed) { now = now.plus(elapsed); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
