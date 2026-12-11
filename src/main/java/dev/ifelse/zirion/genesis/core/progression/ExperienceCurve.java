package dev.ifelse.zirion.genesis.core.progression;

import java.math.BigInteger;

/** Cumulative XP thresholds from GDD §20, independent of physical age. */
public final class ExperienceCurve {
    private ExperienceCurve() {}

    public static BigInteger totalForLevel(int level) {
        if (level < 1) throw new IllegalArgumentException("Level must be positive");
        long transitions = level - 1L;
        var base = BigInteger.valueOf(transitions).multiply(BigInteger.valueOf(80 + 9 * (transitions - 1)));
        // The quadratic surcharge starts on the transition from level 11.
        long n = Math.max(0, transitions - 10);
        var surcharge = BigInteger.valueOf(n).multiply(BigInteger.valueOf(n + 1))
                .multiply(BigInteger.valueOf(2 * n + 1)).divide(BigInteger.TWO);
        return base.add(surcharge);
    }

    public static int levelFor(long experience, int maxLevel) {
        if (experience < 0 || maxLevel < 1) throw new IllegalArgumentException("Invalid XP or maximum level");
        var total = BigInteger.valueOf(experience);
        int low = 1;
        int high = maxLevel;
        while (low < high) {
            int middle = high - (high - low) / 2;
            if (totalForLevel(middle).compareTo(total) <= 0) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return low;
    }
}
