package dev.ifelse.zirion.genesis.control;

import java.time.Duration;

/** Continuous close proximity while presenting a suitable item. */
final class FoodPressure {
    private static final long LIMIT = Duration.ofSeconds(5).toNanos();
    private Long closeSince;

    boolean expired(double distance, boolean holdingFood, long now) {
        if (!holdingFood || !Double.isFinite(distance) || distance > 2) {
            closeSince = null;
            return false;
        }
        if (closeSince == null) closeSince = now;
        return now - closeSince >= LIMIT;
    }
}
