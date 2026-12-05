package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.ACTOR;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.CANDIDATE;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.CLOCK;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.SESSION;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.session;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An operator may lengthen the contact; a new attempt on a known candidate must follow the live rules. */
class TamingLivePolicyTest {
    private static final Instant DEADLINE = CLOCK.plusSeconds(180);

    private static TamingRepository.RetamingRules tenTurns(TamingSessionSnapshot before) {
        var policy = before.state().context().policy();
        var longer = new ServerConfig.Taming(policy.enabled(), policy.minigameEnabled(), policy.initialTrust(), policy.initialFear(),
                policy.trustThreshold(), policy.criticalFearThreshold(), policy.failureFearThreshold(), 10,
                policy.retainedTrustOnInterrupt(), policy.quickTamingEnabled(), policy.quickTamingUnlocksAfterSpeciesTamings(),
                policy.reactionTimerEnabled());
        return new TamingRepository.RetamingRules(7, longer, before.sessionId(), new StateLedger.Version(4, 0));
    }

    private static TamingSessionSnapshot failed(TamingSessionSnapshot start) {
        return failed(start, 96, TamingResolver.Outcome.TURN_LIMIT_FAILURE);
    }

    private static TamingSessionSnapshot failed(TamingSessionSnapshot start, int trust, TamingResolver.Outcome outcome) {
        var context = start.state().context();
        int fear = outcome == TamingResolver.Outcome.FEAR_FAILURE ? 100 : 0;
        return new TamingSessionSnapshot(SESSION, CANDIDATE, ACTOR, new TamingResolver.State(context, trust, fear, 6,
                Map.of(ActionId.PLAY_INVITE, 1, ActionId.SOFT_VOICE, 2, ActionId.GENTLE_APPROACH, 2, ActionId.GIVE_SPACE, 1),
                outcome), CLOCK, Optional.of(DEADLINE), trust, Map.of());
    }

    @Test
    void onlyATurnLimitWithAtLeastTwentyFiveTrustGrantsTenMinutesOfPeace() {
        var start = session(TamingStoreFixtures.candidate());
        assertEquals(Optional.empty(), start.truceUntil());
        assertEquals(Optional.empty(), failed(start, 24, TamingResolver.Outcome.TURN_LIMIT_FAILURE).truceUntil());
        assertEquals(Optional.of(CLOCK.plusSeconds(600)), failed(start, 25, TamingResolver.Outcome.TURN_LIMIT_FAILURE).truceUntil());
        assertEquals(Optional.empty(), failed(start, 96, TamingResolver.Outcome.FEAR_FAILURE).truceUntil());
    }

    @Test
    void aFreshAttemptAfterAFailedOneFollowsTheLiveTurnLimit() {
        var previous = failed(session(TamingStoreFixtures.candidate()));
        assertEquals(6, previous.state().context().policy().maxContactRounds());
        var next = TamingRepository.nextRetamingSession(previous, UUID.randomUUID(), ACTOR, DEADLINE, tenTurns(previous));
        assertEquals(10, next.state().context().policy().maxContactRounds());
        assertEquals(TamingResolver.Outcome.ACTIVE, next.state().outcome());
        assertEquals(0, next.state().turns());
        // Candidate, contact seed, rules and algorithm are not redrawn by a longer contact.
        assertEquals(previous.state().context().contactSeed(), next.state().context().contactSeed());
        assertEquals(previous.state().context().rules(), next.state().context().rules());
        assertEquals(previous.state().context().algorithm(), next.state().context().algorithm());
        assertEquals(previous.candidateId(), next.candidateId());
        assertEquals(7, next.state().context().configRevision());
    }

    @Test
    void withoutLiveRulesAndForAnInterruptedRetryTheStoredRulesStay() {
        var previous = failed(session(TamingStoreFixtures.candidate()));
        var unchanged = TamingRepository.nextRetamingSession(previous, UUID.randomUUID(), ACTOR, DEADLINE, null);
        assertEquals(6, unchanged.state().context().policy().maxContactRounds());
        var context = previous.state().context();
        var interrupted = org.junit.jupiter.api.Assertions.assertInstanceOf(TamingResolver.Interrupted.class,
                new TamingResolver(context).interrupt(
                        new TamingResolver.State(context, 60, 30, 3, Map.of(ActionId.SOFT_VOICE, 3), TamingResolver.Outcome.ACTIVE)));
        var stored = new TamingSessionSnapshot(SESSION, CANDIDATE, ACTOR, interrupted.after(), CLOCK,
                Optional.of(CLOCK.plusSeconds(context.rules().retryCooldownSeconds())), interrupted.retainedTrust(), Map.of());
        var retry = TamingRepository.nextRetamingSession(stored, UUID.randomUUID(), ACTOR, stored.retryAt().orElseThrow(), tenTurns(stored));
        assertEquals(6, retry.state().context().policy().maxContactRounds());
        assertEquals(44, retry.state().trust());
    }
}
