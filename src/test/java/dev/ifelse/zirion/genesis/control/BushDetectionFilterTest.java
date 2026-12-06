package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BushDetectionFilterTest {
    @Test void scalesEachSensorsOwnRangeIncludingBoundary() {
        for (double range : new double[]{2, 8, 10, 12, 40}) {
            double boundary = range * 0.75;
            assertTrue(BushDetectionFilter.withinRange(range, boundary * boundary, 75));
            assertFalse(BushDetectionFilter.withinRange(range, Math.nextUp(boundary * boundary), 75));
        }
        assertTrue(BushDetectionFilter.withinRange(12, 100, 100));
        assertFalse(BushDetectionFilter.withinRange(12, 100, 75));
        assertFalse(BushDetectionFilter.withinRange(12, 0.01, 0));
    }

    @Test void unknownDistanceDoesNotHideThePlayer() {
        assertTrue(BushDetectionFilter.withinRange(10, Double.NaN, 75));
        assertTrue(BushDetectionFilter.withinRange(10, Double.POSITIVE_INFINITY, 75));
        assertTrue(BushDetectionFilter.withinRange(10, -1, 75));
        assertTrue(BushDetectionFilter.withinRange(10, 100, Double.NaN));
        assertTrue(BushDetectionFilter.withinRange(10, 100, -1));
        assertTrue(BushDetectionFilter.withinRange(10, 100, 101));
    }

    @Test void invalidSensorRangesCannotBeInstalled() {
        assertThrows(IllegalArgumentException.class, () -> new BushDetectionFilter(null, -1, false));
        assertThrows(IllegalArgumentException.class, () -> new BushDetectionFilter(null, Double.NaN, false));
        assertThrows(IllegalArgumentException.class, () -> new BushDetectionFilter(null, Double.POSITIVE_INFINITY, true));
    }
}
