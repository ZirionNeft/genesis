package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.control.ContactAdmission;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/** Resumes durable progress, never NPC control or item effects. Collectors are trusted server code. */
public final class SessionResumeCoordinator {
    /** Collected on the world executor by trusted server code; not inferred from elapsed cooldown. */
    public record Fear(StateVersion subjectVersion, int value) {
        public Fear {
            Objects.requireNonNull(subjectVersion);
            if (value < 0 || value > 100) throw new IllegalArgumentException("Invalid current fear");
        }
    }
    public record RetryFrame(ContactAdmission.Frame admission, Optional<Fear> fear) {
        public RetryFrame { Objects.requireNonNull(admission); Objects.requireNonNull(fear); }
    }
    public static final class AdmissionDenied extends IllegalStateException {
        private final ContactAdmission.Denied denial;
        private AdmissionDenied(ContactAdmission.Denied denial) { super("Fresh contact admission denied: " + denial); this.denial = denial; }
        public ContactAdmission.Denied denial() { return denial; }
    }
    /** Not serializable: only a fresh admission and a durable exclusive claim can mint this handle. */
    public static final class Resumed {
        private final SessionResumeCoordinator owner;
        private final TamingRepository.ResumeClaim claim;
        private final ContactAdmission.Passed passed;
        private final Supplier<ContactAdmission.Frame> collector;
        private final Executor world;
        private final Duration budget;
        private Resumed(SessionResumeCoordinator owner, TamingRepository.ResumeClaim claim, ContactAdmission.Passed passed,
                        Supplier<ContactAdmission.Frame> collector, Executor world, Duration budget) {
            this.owner = owner; this.claim = claim; this.passed = passed; this.collector = collector; this.world = world; this.budget = budget;
        }
        public TamingRepository.StoredSession session() { return claim.session(); }
        /** Trusted server snapshot only; caller still coordinates live facts, food reservation and ECS. Old handles become stale. */
        public CompletableFuture<Resumed> save(UUID operation, TamingSessionSnapshot next) { return owner.save(this, operation, next); }
        public CompletableFuture<Void> release() { return owner.repository.releaseResume(claim); }
    }
    private final TamingRepository repository;
    private final ContactAdmission admission;
    private final Clock clock;
    public SessionResumeCoordinator(TamingRepository repository, ContactAdmission admission) {
        this(repository, admission, Clock.systemUTC());
    }
    public SessionResumeCoordinator(TamingRepository repository, ContactAdmission admission, Clock clock) {
        this.repository = Objects.requireNonNull(repository); this.admission = Objects.requireNonNull(admission);
        this.clock = Objects.requireNonNull(clock);
    }
    public CompletableFuture<Resumed> resume(UUID operation, UUID sessionId, UUID actor,
                                             Function<Request, ContactAdmission.Frame> collector, Executor world, Duration budget) {
        if (!repository.managedRuntime()) return CompletableFuture.failedFuture(new IllegalStateException("Managed storage required"));
        var held = new AtomicReference<TamingRepository.ResumeClaim>();
        var work = repository.loadSession(sessionId).thenCompose(saved -> {
            var baseline = saved.orElseThrow(() -> new IllegalArgumentException("Session missing"));
            var snapshot = baseline.snapshot();
            if (!snapshot.actorId().equals(actor) || snapshot.state().outcome() != TamingResolver.Outcome.ACTIVE)
                throw new IllegalArgumentException("Session is not resumable for actor");
            return repository.loadCandidate(snapshot.candidateId()).thenCompose(candidate -> {
                var request = new Request(operation, actor, candidate.orElseThrow().snapshot().candidate().npc(), Intent.ADOPT);
                Supplier<ContactAdmission.Frame> read = () -> collector.apply(request);
                return onWorld(() -> admission.prepare(request, read, world, budget), world).thenCompose(passed ->
                    repository.claimResume(operation, actor, baseline).thenCompose(claim -> {
                        held.set(claim);
                        return recheck(passed, read, world, budget).thenCompose(fresh -> repository.activateResume(claim))
                            .thenCompose(active -> {
                                held.set(active);
                                return recheck(passed, read, world, budget).thenApply(fresh -> new Resumed(this, active, fresh, read, world, budget));
                            });
                    }));
            });
        });
        return cleanupOnFailure(work, held);
    }
    /** Explicit new attempt after INTERRUPTED, never a reset of an existing ACTIVE attempt. */
    public CompletableFuture<Resumed> retry(UUID operation, UUID previousSession, UUID nextSession, UUID actor,
                                           Function<Request, RetryFrame> collector, Executor world, Duration budget) {
        if (!repository.managedRuntime()) return CompletableFuture.failedFuture(new IllegalStateException("Managed storage required"));
        var held = new AtomicReference<TamingRepository.ResumeClaim>();
        var work = repository.loadSession(previousSession).thenCompose(saved -> {
            var baseline = saved.orElseThrow(() -> new IllegalArgumentException("Session missing"));
            var snapshot = baseline.snapshot();
            if (!snapshot.actorId().equals(actor)) throw new IllegalArgumentException("Session actor differs");
            snapshot.checkRetry(nextSession, clock.instant());
            return repository.loadCandidate(snapshot.candidateId()).thenCompose(candidate -> {
                var request = new Request(operation, actor, candidate.orElseThrow().snapshot().candidate().npc(), Intent.ADOPT);
                var observed = new AtomicReference<Fear>();
                Supplier<ContactAdmission.Frame> read = () -> {
                    var frame = collector.apply(request);
                    var fear = frame.fear().orElseThrow(() -> new IllegalStateException("Current fear unknown"));
                    if (!frame.admission().conditions().subjectVersion().equals(Optional.of(fear.subjectVersion()))
                            || fear.value() >= snapshot.state().context().policy().failureFearThreshold())
                        throw new IllegalStateException("Current fear is unavailable or not bound to subject");
                    observed.compareAndSet(null, fear);
                    if (!observed.get().equals(fear)) throw new IllegalStateException("Current fear changed during admission");
                    return frame.admission();
                };
                return onWorld(() -> admission.prepare(request, read, world, budget), world).thenCompose(passed ->
                    repository.claimRetry(operation, actor, baseline, nextSession, clock.instant()).thenCompose(pending -> {
                        held.set(pending.reservation());
                        return recheck(passed, read, world, budget)
                            .thenCompose(fresh -> repository.activateRetry(pending, observed.get().value(), clock.instant()))
                            .thenCompose(active -> {
                                held.set(active);
                                return recheck(passed, read, world, budget).thenApply(fresh ->
                                    new Resumed(this, active, fresh, () -> collector.apply(request).admission(), world, budget));
                            });
                    }));
            });
        });
        return cleanupOnFailure(work, held);
    }
    private CompletableFuture<Resumed> save(Resumed handle, UUID operation, TamingSessionSnapshot next) {
        var held = new AtomicReference<>(handle.claim);
        var work = recheck(handle.passed, handle.collector, handle.world, handle.budget)
            .thenCompose(fresh -> repository.saveResumed(operation, handle.claim, next))
            .thenCompose(updated -> {
                held.set(updated);
                return recheck(handle.passed, handle.collector, handle.world, handle.budget)
                    .thenApply(fresh -> new Resumed(this, updated, fresh, handle.collector, handle.world, handle.budget));
            });
        return cleanupOnFailure(work, held);
    }
    private CompletableFuture<ContactAdmission.Passed> recheck(ContactAdmission.Passed passed, Supplier<ContactAdmission.Frame> collector,
                                                              Executor world, Duration budget) {
        return onWorld(() -> admission.revalidate(passed, collector, world, budget), world);
    }
    private static CompletableFuture<ContactAdmission.Passed> onWorld(Supplier<CompletableFuture<ContactAdmission.Result>> action, Executor world) {
        return CompletableFuture.supplyAsync(action, world).thenCompose(Function.identity()).thenApply(result -> {
            if (result instanceof ContactAdmission.Passed passed) return passed;
            throw new AdmissionDenied((ContactAdmission.Denied)result);
        });
    }
    private <T> CompletableFuture<T> cleanupOnFailure(CompletableFuture<T> work, AtomicReference<TamingRepository.ResumeClaim> held) {
        // Never release a later winner: release CAS checks the exact lease version/issuer/epoch.
        return work.exceptionallyCompose(failure -> {
            var claim = held.get();
            if (claim == null) return CompletableFuture.failedFuture(failure);
            return repository.releaseResume(claim).handle((ignored, cleanup) -> {
                if (cleanup != null) failure.addSuppressed(cleanup);
                throw new CompletionException(failure);
            });
        });
    }
}
