package dev.karadurmus.metergrid.sim;

/**
 * Randomness as a pure function of what it is for, so that the town behaves the same however fast it is played and
 * whatever order its meters are asked in.
 */
final class Noise {

    private Noise() {
    }

    /** Uniform in [0, 1). */
    static double of(long seed, long a, long b, int salt) {
        long z = seed * 0x9E3779B97F4A7C15L + a * 0xBF58476D1CE4E5B9L + b * 0x94D049BB133111EBL + salt;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (z >>> 11) * 0x1.0p-53;
    }

    /** Roughly normal with mean 0 and deviation 1. */
    static double gauss(long seed, long a, long b, int salt) {
        return (of(seed, a, b, salt) + of(seed, a, b, salt + 1000) + of(seed, a, b, salt + 2000) - 1.5) * 2;
    }
}
