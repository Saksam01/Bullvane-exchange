package dev.bullvane.engine;

/** A small, fast, well-mixing 64-bit hash for fingerprints (not for security). */
final class Hashing {

    static final long SEED = 0x9E3779B97F4A7C15L;

    private Hashing() {
    }

    static long mix(long h, long value) {
        h ^= value * 0xC2B2AE3D27D4EB4FL;
        h = Long.rotateLeft(h, 31) * 0x9E3779B97F4A7C15L;
        return h ^ (h >>> 29);
    }
}
