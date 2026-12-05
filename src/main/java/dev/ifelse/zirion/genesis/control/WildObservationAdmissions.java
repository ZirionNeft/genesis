package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;

/** A completed observation permits new contact with this loaded animal for five minutes. */
final class WildObservationAdmissions {
    private static final long VALID_NANOS = Duration.ofMinutes(5).toNanos();

    private record Observers(Map<UUID, Long> deadlines, long latestDeadline) {}

    private final Map<Ref<EntityStore>, Observers> byTarget = new WeakHashMap<>();
    private final LongSupplier nanoTime;

    WildObservationAdmissions(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    synchronized void remember(Ref<EntityStore> target, UUID actor) {
        if (!target.isValid()) return;
        long now = nanoTime.getAsLong();
        var current = byTarget.get(target);
        var deadlines = current == null ? new HashMap<UUID, Long>() : current.deadlines();
        deadlines.values().removeIf(deadline -> now - deadline >= 0);
        long deadline = now + VALID_NANOS;
        deadlines.put(actor, deadline);
        byTarget.put(target, new Observers(deadlines, deadline));
    }

    synchronized boolean allows(Ref<EntityStore> target, UUID actor) {
        if (!target.isValid()) return false;
        var viewers = byTarget.get(target);
        if (viewers == null) return false;
        var deadline = viewers.deadlines().get(actor);
        if (deadline == null) return false;
        if (nanoTime.getAsLong() - deadline < 0) return true;
        viewers.deadlines().remove(actor);
        if (viewers.deadlines().isEmpty()) byTarget.remove(target);
        return false;
    }

    synchronized boolean hasObservers(Ref<EntityStore> target) {
        var viewers = byTarget.get(target);
        if (viewers == null) return false;
        if (target.isValid() && nanoTime.getAsLong() - viewers.latestDeadline() < 0) return true;
        byTarget.remove(target);
        return false;
    }

    synchronized void forget(Ref<EntityStore> target) {
        byTarget.remove(target);
    }

    synchronized void clear() {
        byTarget.clear();
    }
}
