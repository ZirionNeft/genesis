package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Threat detection times for the players targeted during one encounter. */
final class PredatorAttackGrace {
    private static final long WINDOW_NANOS = Duration.ofSeconds(2).toNanos();

    private final Map<Ref<EntityStore>, Long> deadlines = new HashMap<>();
    private Ref<EntityStore> lastPlayer;
    private long lastDeadline;
    private boolean armed;
    private boolean blocked;

    Ref<EntityStore> player(Ref<EntityStore> marked, boolean isPlayer, long now) {
        if (blocked) return null;
        if (marked != null) {
            lastPlayer = isPlayer ? marked : null;
            if (isPlayer && !deadlines.containsKey(marked)) {
                lastDeadline = now + WINDOW_NANOS;
                deadlines.put(marked, lastDeadline);
                armed = true;
            }
        }
        if (lastPlayer == null || !lastPlayer.isValid()) return null;
        return now - deadlines.get(lastPlayer) < 0 ? lastPlayer : null;
    }

    void block(long now) {
        deadlines.clear();
        lastPlayer = null;
        lastDeadline = now + WINDOW_NANOS;
        armed = true;
        blocked = true;
    }

    boolean expired(long now) {
        return !armed || now - lastDeadline >= 0;
    }
}
