package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Request;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Optional server checks over immutable requests. Always off tick; failure/timeout never becomes approval. */
public final class BeforeContactChecks {
    @FunctionalInterface public interface Check { CompletionStage<Boolean> evaluate(Request request); }
    public enum Outcome { PASS, VETO, ERROR, TIMEOUT, UNAVAILABLE }
    private final Executor executor;
    private final Map<ContentId, Check> checks = new TreeMap<>();
    private boolean frozen;
    public BeforeContactChecks(Executor executor) { this.executor = Objects.requireNonNull(executor); }
    public synchronized void register(ContentId id, Check check) {
        Objects.requireNonNull(id); Objects.requireNonNull(check);
        if (frozen || checks.putIfAbsent(id, check) != null) throw new IllegalStateException("Before registry closed or duplicate");
    }
    public synchronized void freeze() { frozen = true; }
    public CompletableFuture<Outcome> evaluate(Request request, Duration budget) {
        Objects.requireNonNull(request); Objects.requireNonNull(budget);
        long nanos = budget.toNanos(); if (nanos <= 0) throw new IllegalArgumentException("Positive server timeout required");
        final List<Check> captured;
        synchronized (this) {
            if (!frozen) return CompletableFuture.completedFuture(Outcome.UNAVAILABLE);
            captured = List.copyOf(checks.values());
        }
        var settled = new java.util.concurrent.atomic.AtomicBoolean();
        CompletableFuture<Outcome> result = CompletableFuture.completedFuture(Outcome.PASS);
        for (Check check : captured) {
            result = result.thenCompose(previous -> {
                if (settled.get()) return CompletableFuture.completedFuture(Outcome.TIMEOUT);
                if (previous != Outcome.PASS) return CompletableFuture.completedFuture(previous);
                return CompletableFuture.supplyAsync(() -> Objects.requireNonNull(check.evaluate(request)), executor)
                        .thenCompose(CompletionStage::toCompletableFuture)
                        .handle((approved, failure) -> failure != null || approved == null ? Outcome.ERROR : approved ? Outcome.PASS : Outcome.VETO);
            });
        }
        return result.orTimeout(nanos, TimeUnit.NANOSECONDS).handle((outcome, failure) -> {
            settled.set(true);
            if (failure == null) return outcome;
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
            return cause instanceof TimeoutException ? Outcome.TIMEOUT : Outcome.ERROR;
        });
    }
}
