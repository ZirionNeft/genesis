package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WildObservationAdmissionsTest {
    private static final long FIVE_MINUTES = Duration.ofMinutes(5).toNanos();

    private final AtomicLong now = new AtomicLong();
    private final WildObservationAdmissions admissions = new WildObservationAdmissions(now::get);
    private final Ref<EntityStore> npc = new Ref<>(null, 1);
    private final UUID observer = UUID.randomUUID();

    @Test
    void onlyTheObserverCanStartOnThatNpcUntilFiveMinutesHaveElapsed() {
        assertFalse(admissions.hasObservers(npc));
        assertFalse(admissions.allows(npc, observer));
        admissions.remember(npc, observer);
        assertFalse(admissions.allows(npc, UUID.randomUUID()));
        assertFalse(admissions.allows(new Ref<>(null, 2), observer));
        now.set(FIVE_MINUTES - 1);
        assertTrue(admissions.hasObservers(npc));
        assertTrue(admissions.allows(npc, observer));
        now.incrementAndGet();
        assertFalse(admissions.hasObservers(npc));
        assertFalse(admissions.allows(npc, observer));
    }

    @Test
    void repeatingObservationRefreshesOnlyThatPlayersDeadline() {
        var other = UUID.randomUUID();
        admissions.remember(npc, observer);
        admissions.remember(npc, other);
        now.set(FIVE_MINUTES - 1);
        admissions.remember(npc, observer);
        now.incrementAndGet();
        assertTrue(admissions.hasObservers(npc));
        assertTrue(admissions.allows(npc, observer));
        assertFalse(admissions.allows(npc, other));
        now.set(2 * FIVE_MINUTES - 1);
        assertFalse(admissions.allows(npc, observer));
    }

    @Test
    void unloadingClearsEveryAdmissionForThatNpcEvenIfItsIndexIsReused() {
        var other = UUID.randomUUID();
        var remainingNpc = new Ref<EntityStore>(null, 2);
        admissions.remember(npc, observer);
        admissions.remember(npc, other);
        admissions.remember(remainingNpc, observer);

        admissions.forget(npc);
        assertFalse(admissions.allows(npc, observer));
        assertFalse(admissions.allows(npc, other));
        assertFalse(admissions.allows(new Ref<>(null, 1), observer));
        assertTrue(admissions.allows(remainingNpc, observer));
    }
}
