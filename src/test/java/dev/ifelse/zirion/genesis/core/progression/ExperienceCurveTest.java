package dev.ifelse.zirion.genesis.core.progression;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExperienceCurveTest {
    @Test void matchesEveryThresholdInTheGdd() {
        long experience = 0;
        for (int level = 1; level <= 30; level++) {
            assertEquals(BigInteger.valueOf(experience), ExperienceCurve.totalForLevel(level));
            assertEquals(level, ExperienceCurve.levelFor(experience, 30));
            if (level > 1) assertEquals(level - 1, ExperienceCurve.levelFor(experience - 1, 30));
            int surcharge = Math.max(0, level - 10);
            experience += 80 + 18 * (level - 1) + 3 * surcharge * surcharge;
        }
        assertEquals(30, ExperienceCurve.levelFor(17_038, 30));
        assertEquals(12, ExperienceCurve.levelFor(Long.MAX_VALUE, 12));
    }
}
