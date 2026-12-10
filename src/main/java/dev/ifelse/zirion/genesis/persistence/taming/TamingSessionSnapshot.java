package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import java.time.Instant;
import java.util.*;

/** Durable math/session data only. ACTIVE/SUCCEEDED never constitutes a live contact lease or adoption. */
public record TamingSessionSnapshot(UUID sessionId, UUID candidateId, UUID actorId, TamingResolver.State state,
                                    Instant updatedAt, Optional<Instant> retryAt, int retainedTrust,
                                    Map<RulesetVersion, ImmutableBytes> extensions) {
    public TamingSessionSnapshot {
        Objects.requireNonNull(sessionId); Objects.requireNonNull(candidateId); Objects.requireNonNull(actorId);
        Objects.requireNonNull(state); Objects.requireNonNull(updatedAt); Objects.requireNonNull(retryAt);
        extensions = CandidateSnapshot.checkedExtensions(extensions);
        int retained = state.trust(); boolean retry = false;
        switch (state.outcome()) {
            case INTERRUPTED -> {
                var active = new TamingResolver.State(state.context(), state.trust(), state.fear(), state.turns(), state.uses(), TamingResolver.Outcome.ACTIVE);
                retained = ((TamingResolver.Interrupted)new TamingResolver(state.context()).interrupt(active)).retainedTrust(); retry = true;
            }
            case FEAR_FAILURE, TURN_LIMIT_FAILURE -> retry = true;
            default -> { }
        }
        var expected = retry ? Optional.of(updatedAt.plusSeconds(state.context().rules().retryCooldownSeconds())) : Optional.<Instant>empty();
        if (retainedTrust != retained || !retryAt.equals(expected)) throw new IllegalArgumentException("Retained trust/retry deadline differs from the retained rules");
    }
    public static TamingSessionSnapshot start(UUID session, UUID candidate, UUID actor, TamingResolver resolver, Instant now) {
        var state = resolver.start();
        return new TamingSessionSnapshot(session, candidate, actor, state, now, Optional.empty(), state.trust(), Map.of());
    }
    void checkRetry(UUID nextSession, Instant now) {
        Objects.requireNonNull(nextSession); Objects.requireNonNull(now);
        if (nextSession.equals(sessionId) || state.outcome() != TamingResolver.Outcome.INTERRUPTED)
            throw new IllegalArgumentException("A new session requires an interrupted attempt");
        if (now.isBefore(retryAt.orElseThrow())) throw new IllegalStateException("Taming retry cooldown has not expired");
    }
    /** New attempt identity; candidate, actor, seed and retained definitions remain unchanged. */
    public TamingSessionSnapshot retry(UUID nextSession, Instant now, int currentFear) {
        checkRetry(nextSession, now);
        var next = new TamingResolver(state.context()).retry(state, currentFear);
        if (next.trust() != retainedTrust) throw new IllegalArgumentException("Retained trust differs");
        return new TamingSessionSnapshot(nextSession, candidateId, actorId, next, now, Optional.empty(), retainedTrust, extensions);
    }
    /** Persist a server-produced resolver transition; this does not debit proposed food or qualify world facts. */
    public TamingSessionSnapshot after(TamingResolver.Result transition, Instant now) {
        if (now.isBefore(updatedAt)) throw new IllegalArgumentException("Session time moved backwards");
        TamingResolver.State next; int retained, cooldown;
        if (transition instanceof TamingResolver.Turn turn && turn.before().equals(state)) {
            next = turn.after(); retained = next.trust(); cooldown = turn.retryCooldownSeconds();
            if (next.turns() != state.turns() + 1) throw new IllegalArgumentException("Invalid turn progression");
        } else if (transition instanceof TamingResolver.Attacked hit && hit.before().equals(state)) {
            if (!new TamingResolver(state.context()).attacked(state).equals(hit))
                throw new IllegalArgumentException("Invalid confirmed hit");
            next = hit.after(); retained = next.trust(); cooldown = hit.retryCooldownSeconds();
        } else if (transition instanceof TamingResolver.Interrupted interrupted && interrupted.before().equals(state)) {
            var expected = new TamingResolver(state.context()).interrupt(state);
            if (!expected.equals(interrupted)) throw new IllegalArgumentException("Invalid interruption");
            next = interrupted.after(); retained = interrupted.retainedTrust(); cooldown = interrupted.retryCooldownSeconds();
        } else {
            throw new IllegalArgumentException("Missing/mismatched accepted transition");
        }
        return new TamingSessionSnapshot(sessionId, candidateId, actorId, next, now,
                cooldown > 0 ? Optional.of(now.plusSeconds(cooldown)) : terminalRetry(next) ? Optional.of(now) : Optional.empty(), retained, extensions);
    }
    private static boolean terminalRetry(TamingResolver.State state) {
        return state.outcome() == TamingResolver.Outcome.INTERRUPTED || state.outcome() == TamingResolver.Outcome.FEAR_FAILURE
                || state.outcome() == TamingResolver.Outcome.TURN_LIMIT_FAILURE;
    }
    public boolean canStartRetaming(Instant now) {
        return state.outcome() == TamingResolver.Outcome.SUCCEEDED
                || retryAt.filter(deadline -> !now.isBefore(deadline)).isPresent();
    }

    public Optional<Instant> truceUntil() {
        return state.outcome() == TamingResolver.Outcome.TURN_LIMIT_FAILURE && retainedTrust >= 25
                ? Optional.of(updatedAt.plusSeconds(600)) : Optional.empty();
    }
}
