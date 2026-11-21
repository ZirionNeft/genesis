package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NativeSubjectVersionsTest {
    @Test void emptySetAfterTransientReservationCannotReuseItsBaseline() {
        var reservations = new HashSet<UUID>();
        var previouslyClear = NativeSubjectVersions.ReservationFence.capture(reservations);
        assertNotNull(previouslyClear);
        assertTrue(previouslyClear.current(reservations));
        assertTrue(previouslyClear.current(reservations));

        var actor = UUID.randomUUID();
        reservations.add(actor);
        assertNull(NativeSubjectVersions.ReservationFence.capture(reservations));
        reservations.remove(actor);

        assertFalse(previouslyClear.current(reservations));
        assertTrue(NativeSubjectVersions.ReservationFence.capture(reservations).current(reservations));
    }

    @Test void unknownSetAndReplacementCannotValidateClearReservation() {
        var reservations = new HashSet<UUID>();
        var baseline = NativeSubjectVersions.ReservationFence.capture(reservations);
        assertNotNull(baseline);
        assertFalse(baseline.current(new HashSet<>()));
        assertNull(NativeSubjectVersions.ReservationFence.capture(Set.of()));
        assertNull(NativeSubjectVersions.ReservationFence.capture(null));
    }
}
