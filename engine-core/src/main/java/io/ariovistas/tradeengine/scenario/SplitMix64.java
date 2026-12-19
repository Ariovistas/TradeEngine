package io.ariovistas.tradeengine.scenario;

/**
 * Versioned pseudo-random generator (SplitMix64). Written out here rather than taken from the JDK
 * so a seed gives the same trace on every Java version.
 */
public final class SplitMix64 {
    public static final int VERSION = 1;
    private long state;

    public SplitMix64(long seed) {
        this.state = seed;
    }

    public long nextLong() {
        state += 0x9E3779B97F4A7C15L;
        long z = state;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Uniform-ish integer in [0, bound). */
    public int nextInt(int bound) {
        if (bound <= 0) throw new IllegalArgumentException("bound must be positive");
        return (int) Long.remainderUnsigned(nextLong(), bound);
    }

    /** Integer in [lo, hi]. */
    public long between(long lo, long hi) {
        return lo + nextInt((int) (hi - lo + 1));
    }
}
