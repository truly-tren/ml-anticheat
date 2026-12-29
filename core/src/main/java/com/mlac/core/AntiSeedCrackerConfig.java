package com.mlac.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;

/**
 * Opt-in Anti-SeedCracker configuration and deterministic secret-keyed seed mixing utilities.
 *
 * <p>On PaperMC, enabling this causes ML-Anticheat to patch {@code config/paper-world-defaults.yml}
 * to use Paper's native {@code feature-seeds}, {@code structure-seeds}, and {@code slime-chunk-seed}
 * randomization. On Fabric, it enables ML-Anticheat's built-in worldgen mixin engine backed by a
 * persistent {@code secretSeed} stored in {@code config/mlac/antiseedcracker.json}.</p>
 *
 * <p><b>Warning:</b> Randomizing worldgen salts only protects <em>newly generated</em> chunks and
 * permanently breaks vanilla seed parity (e.g. Chunkbase). It is strictly opt-in (disabled by default).</p>
 */
public class AntiSeedCrackerConfig {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    public static final long VANILLA_SLIME_SALT = 987234911L;
    public static final int MAX_STARTUP_WARNINGS = 10;
    public static final String WARNING_COUNT_FILE = "antiseedcracker-warn-count";
    private static final long GOLDEN = 0x9e3779b97f4a7c15L;

    public static final long DOMAIN_CONCENTRIC_RINGS = fnv1a64("mlac:concentric_rings");
    public static final long DOMAIN_SLIME_CHUNK = fnv1a64("mlac:slime_chunk");
    public static final long DOMAIN_END_SPIKES = fnv1a64("mlac:end_spikes");
    public static final long DOMAIN_STRUCTURE_BASE = fnv1a64("mlac:structure_base");
    public static final long DOMAIN_STRUCTURE_SALT = fnv1a64("mlac:structure_salt");
    public static final long DOMAIN_STRUCTURE_FREQ = fnv1a64("mlac:structure_freq");
    public static final long DOMAIN_FEATURE_BASE = fnv1a64("mlac:feature_base");

    /** Master opt-in switch. Disabled by default so existing servers are never silently altered. */
    public boolean enabled = false;

    /** Randomize per-feature / decorator seeds (ores, trees, geodes, dungeons, etc.). */
    public boolean randomizeFeatureSeeds = true;

    /** Randomize structure-set placement seeds and stronghold concentric ring seeds. */
    public boolean randomizeStructureSeeds = true;

    /** Randomize slime-chunk derivation so slime farms cannot leak the world seed. */
    public boolean randomizeSlimeChunkSeed = true;

    /** Fabric only: randomize the main End island obsidian spike heights/positions. */
    public boolean randomizeEndSpikes = true;

    /**
     * Fabric only: persistent 64-bit secret seed used to derive independent worldgen seeds.
     * If left at {@code 0} when enabled, a cryptographically random value is generated once
     * and persisted to {@code config/mlac/antiseedcracker.json}.
     */
    public long secretSeed = 0L;

    public boolean isActive() {
        return enabled;
    }

    /** Generates a non-zero positive 63-bit random seed suitable for YAML and JSON configs. */
    public static long generateNonZeroSecret() {
        long v;
        do {
            v = SECURE_RANDOM.nextLong() & Long.MAX_VALUE;
        } while (v == 0L || v == VANILLA_SLIME_SALT);
        return v;
    }

    /** SplitMix64 finalizer — fast, deterministic, high avalanche. */
    public static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** Stable 64-bit FNV-1a hash (independent of JVM version or process). */
    public static long fnv1a64(CharSequence s) {
        long h = 0xcbf29ce484222325L;
        if (s == null) return h;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** Derives an independent 64-bit seed from {@code secretSeed}, a domain hash, and an input value. */
    public static long deriveLong(long secretSeed, long domainHash, long original) {
        return mix64(secretSeed ^ mix64(domainHash + 0x9e3779b97f4a7c15L) ^ mix64(original));
    }

    /** Derives an independent 64-bit seed from {@code secretSeed}, a domain label, and an input value. */
    public static long deriveLong(long secretSeed, String domain, long original) {
        return deriveLong(secretSeed, fnv1a64(domain), original);
    }

    /** Derives an independent non-negative 31-bit structure salt from {@code secretSeed} and the vanilla salt. */
    public static int deriveInt(long secretSeed, long domainHash, int original) {
        return (int) (deriveLong(secretSeed, domainHash, original) & 0x7fffffffL);
    }

    /** Derives a per-structure 64-bit seed keyed by its placement salt. */
    public static long deriveStructureSeed(long secretSeed, long levelSeed, int placementSalt) {
        return mix64(secretSeed ^ mix64(DOMAIN_STRUCTURE_BASE + placementSalt * 0x9e3779b97f4a7c15L) ^ mix64(levelSeed));
    }

    /** Derives a per-feature 64-bit decoration seed keyed by the feature identifier and chunk decoration seed. */
    public static long deriveFeatureSeed(long secretSeed, long featureKeyHash, long baseDecorationSeed) {
        return mix64(secretSeed ^ mix64(DOMAIN_FEATURE_BASE + featureKeyHash) ^ mix64(baseDecorationSeed));
    }

    /**
     * Immutable hot-path snapshot with domain hashes precomputed once at config load.
     * Mixins perform a single volatile null-check and skip redundant domain hashing.
     */
    public record RuntimeSeeds(
        long secretSeed,
        boolean features,
        boolean structures,
        boolean slime,
        boolean endSpikes,
        long concentricRingsKey,
        long slimeKey,
        long endSpikesKey,
        long featureBaseKey,
        long structureSaltKey
    ) {
        public long deriveConcentricRings(long original) {
            return mix64(concentricRingsKey ^ mix64(original));
        }

        public long deriveSlime(long original) {
            return mix64(slimeKey ^ mix64(original));
        }

        public long deriveEndSpikes(long original) {
            return mix64(endSpikesKey ^ mix64(original));
        }

        public long deriveDecorationSeed(long levelSeed) {
            return mix64(featureBaseKey ^ mix64(levelSeed));
        }

        public long deriveFeatureSeedFast(long featureKeyHash, long baseDecorationSeed) {
            return mix64(secretSeed ^ mix64(DOMAIN_FEATURE_BASE + featureKeyHash) ^ mix64(baseDecorationSeed));
        }

        public long deriveStructureSeedFast(long levelSeed, int placementSalt) {
            return mix64(secretSeed ^ mix64(DOMAIN_STRUCTURE_BASE + placementSalt * GOLDEN) ^ mix64(levelSeed));
        }

        public int deriveStructureSaltFast(int originalSalt) {
            return (int) (mix64(structureSaltKey ^ mix64(originalSalt)) & 0x7fffffffL);
        }

        public long deriveStructureFreqSeedFast(long levelSeed, int placementSalt) {
            return mix64(secretSeed ^ mix64(DOMAIN_STRUCTURE_FREQ + placementSalt * GOLDEN) ^ mix64(levelSeed));
        }
    }

    /** Builds a precomputed {@link RuntimeSeeds} snapshot, or {@code null} if inactive or missing secret. */
    public RuntimeSeeds toRuntimeSeeds() {
        if (!enabled || secretSeed == 0L) {
            return null;
        }
        return new RuntimeSeeds(
            secretSeed,
            randomizeFeatureSeeds,
            randomizeStructureSeeds,
            randomizeSlimeChunkSeed,
            randomizeEndSpikes,
            secretSeed ^ mix64(DOMAIN_CONCENTRIC_RINGS + GOLDEN),
            secretSeed ^ mix64(DOMAIN_SLIME_CHUNK + GOLDEN),
            secretSeed ^ mix64(DOMAIN_END_SPIKES + GOLDEN),
            secretSeed ^ mix64(DOMAIN_FEATURE_BASE + GOLDEN),
            secretSeed ^ mix64(DOMAIN_STRUCTURE_SALT + GOLDEN)
        );
    }

    /**
     * Records a startup warning in {@code dataDir/antiseedcracker-warn-count}.
     *
     * @return the 1-based warning number ({@code 1..MAX_STARTUP_WARNINGS}) if it should be printed,
     *         or {@code 0} if the limit has already been reached and the warning should be silenced.
     */
    public static int consumeStartupWarning(Path dataDir) {
        if (dataDir == null) {
            return 1;
        }
        Path file = dataDir.resolve(WARNING_COUNT_FILE);
        int current = 0;
        try {
            if (Files.isRegularFile(file)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
                current = Math.max(0, Integer.parseInt(raw));
            }
        } catch (IOException | NumberFormatException ignored) {
            current = 0;
        }
        if (current >= MAX_STARTUP_WARNINGS) {
            return 0;
        }
        int next = current + 1;
        try {
            Files.createDirectories(dataDir);
            Files.writeString(file, Integer.toString(next) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Best-effort persistence; still return next so admin sees the warning.
        }
        return next;
    }
}
