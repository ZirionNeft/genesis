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
    private volatile List<Check> frozen;
    public BeforeContactChecks(Executor executor) { this.executor = Objects.requireNonNull(executor); }
    public synchronized void register(ContentId id, Check check) {
        Objects.requireNonNull(id); Objects.requireNonNull(check);
        if (frozen != null || checks.putIfAbsent(id, check) != null) throw new IllegalStateException("Before registry closed or duplicate");
    }

    public synchronized void freeze() {
        if (frozen != null) return;
        frozen = List.copyOf(checks.values());
        checks.clear();
    }

    public CompletableFuture<Outcome> evaluate(Request request, Duration budget) {
        Objects.requireNonNull(request); Objects.requireNonNull(budget);
        long nanos = budget.toNanos();
        if (nanos <= 0) throw new IllegalArgumentException("Positive server timeout required");
        var captured = frozen;
        if (captured == null) return CompletableFuture.completedFuture(Outcome.UNAVAILABLE);
        if (captured.isEmpty()) return CompletableFuture.completedFuture(Outcome.PASS);

        long deadline = System.nanoTime() + nanos;
        CompletableFuture<Outcome> result = CompletableFuture.completedFuture(Outcome.PASS);
        for (Check check : captured) {
            result = result.thenCompose(previous -> previous == Outcome.PASS
                    ? run(check, request, deadline) : CompletableFuture.completedFuture(previous));
        }
        return result.handle((outcome, failure) -> {
            if (deadline - System.nanoTime() <= 0) return Outcome.TIMEOUT;
            return failure == null ? outcome : Outcome.ERROR;
        }).completeOnTimeout(Outcome.TIMEOUT, deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    private CompletableFuture<Outcome> run(Check check, Request request, long deadline) {
        return CompletableFuture.supplyAsync(() -> {
            // A callback queued before the deadline may reach the executor after it.
            if (deadline - System.nanoTime() <= 0) return CompletableFuture.completedFuture(Outcome.TIMEOUT);
            return check.evaluate(request).thenApply(approved -> {
                if (approved == null) return Outcome.ERROR;
                return approved ? Outcome.PASS : Outcome.VETO;
            });
        }, executor).thenCompose(stage -> stage);
    }
}
