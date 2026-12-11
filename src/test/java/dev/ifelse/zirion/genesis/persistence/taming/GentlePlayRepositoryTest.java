package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class GentlePlayRepositoryTest {
    @TempDir Path directory;

    @Test void partialCreditsAndCooldownSurviveRestartAndTheFirstBondIsEarnedOnlyOnce() throws Exception {
        var path = directory.resolve("care.db");
        var ledger = await(SqliteLedger.create(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        var rules = BUNDLE.gameplayRules().gentlePlay();
        var owner = adopt(ledger);
        var firstRepo = care(ledger, CLOCK);
        var first = await(firstRepo.prepare(NPC, ACTOR, owner, rules));
        var duplicateStart = await(firstRepo.prepare(NPC, ACTOR, owner, rules));
        assertTrue(first.cooldown().isZero());
        assertTrue(await(firstRepo.credit(first.session(), 2)).isEmpty());
        var firstCredit = await(firstRepo.credit(first.session(), 1)).orElseThrow();
        assertEquals(new GentlePlayRepository.Progress(71, 0, false), firstCredit);
        assertEquals(firstCredit, await(firstRepo.credit(first.session(), 1)).orElseThrow());
        assertTrue(await(firstRepo.credit(duplicateStart.session(), 1)).isEmpty());
        for (int index = 2; index <= 4; index++) {
            var progress = await(firstRepo.credit(first.session(), index)).orElseThrow();
            assertEquals(70 + index, progress.comfort());
            assertEquals(index == 4 ? 1 : 0, progress.bond());
        }
        await(ledger.closeAsync());

        var reopened = await(SqliteLedger.open(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var early = care(reopened, CLOCK.plusSeconds(60));
            assertEquals(Duration.ofMinutes(2), await(early.prepare(NPC, ACTOR, owner, rules)).cooldown());
            assertEquals(firstCredit, await(early.credit(first.session(), 1)).orElseThrow());

            var later = care(reopened, CLOCK.plus(rules.cooldown()));
            assertTrue(await(later.credit(first.session(), 5)).isEmpty());
            var next = await(later.prepare(NPC, ACTOR, owner, rules));
            assertTrue(next.cooldown().isZero());
            for (int index = 1; index <= 10; index++) {
                var progress = await(later.credit(next.session(), index)).orElseThrow();
                assertEquals(74 + index, progress.comfort());
                assertEquals(Math.min(4 + index, 10) * 3 / 10, progress.bond());
                assertEquals(index == 10, progress.finished());
            }
        } finally {
            await(reopened.closeAsync());
        }
    }

    @Test void onlyTheCurrentOwnerCanStartAndReleaseFencesUncommittedCredits() throws Exception {
        var ledger = await(SqliteLedger.create(directory.resolve("release.db"), STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var owner = adopt(ledger);
            var rules = BUNDLE.gameplayRules().gentlePlay();
            var repository = care(ledger, CLOCK);
            assertThrows(ExecutionException.class, () -> await(repository.prepare(NPC, UUID.randomUUID(), owner, rules)));
            var first = await(repository.prepare(NPC, ACTOR, owner, rules)).session();
            await(repository.credit(first, 1));
            var taming = new TamingRepository(ledger, Runnable::run);
            await(taming.releaseNpc(UUID.randomUUID(), ACTOR, NPC, owner));
            assertThrows(ExecutionException.class, () -> await(repository.credit(first, 2)));
            assertEquals(71, await(repository.credit(first, 1)).orElseThrow().comfort());
        } finally {
            await(ledger.closeAsync());
        }
    }

    private static GentlePlayRepository care(StateLedger ledger, Instant time) {
        var taming = new TamingRepository(ledger, Runnable::run);
        return new GentlePlayRepository(ledger, taming, Runnable::run, Clock.fixed(time, ZoneOffset.UTC));
    }

    private static StateLedger.Version adopt(StateLedger ledger) throws Exception {
        var taming = new TamingRepository(ledger, Runnable::run);
        var candidate = candidate();
        await(taming.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> candidate));
        var attempt = await(taming.begin(UUID.randomUUID(), session(candidate)));
        int step = 0;
        for (var action : List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_TOUCH)) {
            attempt = await(taming.save(UUID.randomUUID(), ACTOR, attempt.version(), turn(attempt.snapshot(), action, ++step)));
        }
        var owned = await(taming.commitAdoption(UUID.randomUUID(), ACTOR, NPC, SESSION, attempt.version(),
                Optional.of(ControlRoleBinding.WOLF_BLACK)));
        await(taming.confirmRoleInstalled(await(taming.loadNpcControlState(NPC)).orElseThrow()));
        return owned.version();
    }
}
