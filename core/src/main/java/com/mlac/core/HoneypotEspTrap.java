package com.mlac.core;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntPredicate;

/**
 * Zero-lag Honeypot ESP / KillAura / Wallhack bait entity tracker.
 *
 * Places at most 1 fake client-side entity (never added to the real world) strictly behind
 * solid occluding blocks 12-24 blocks from the player for ~5-9 seconds:
 * - Entity ID, mob type, distance, angle, vertical offset, look angles, and timing are randomized
 *   so cheat clients cannot fingerprint and skip the bait.
 * - Invisible to legitimate players (no Tab-List flash, no real entity, short lifetime).
 * - Attacking the fake entity ID is 100% mathematical KillAura / through-wall ESP proof.
 * - Tracking/staring straight at the hidden entity (<4.5 deg) across separate spawns flags ESP/Tracers.
 */
public final class HoneypotEspTrap {
    public static final long SPAWN_COOLDOWN_MS = 35_000L;
    public static final long LIFETIME_MS = 6_000L;
    public static final float STARE_ANGLE_DEG = 4.5f;

    public record SpawnCandidate(double x, double y, double z, float yaw, float pitch) {}

    private boolean active = false;
    private int entityId = -1;
    private UUID entityUuid = null;
    private double bx, by, bz;
    private float currentYaw = 0f;
    private float currentPitch = 0f;
    private long nextLookUpdateMs = 0L;
    private double aimHeightOffset = 1.2;
    private long spawnedAtMs = -1_000_000L;
    private long expiresAtMs = -1_000_000L;
    private long lastSpawnMs = -1_000_000L;
    private long nextAllowedSpawnMs = -1_000_000L;

    private int stareTicks = 0;
    private boolean countedStareThisSpawn = false;
    private int totalStareSpawns = 0;
    private int totalAttackHits = 0;

    /**
     * Allocate a randomized positive entity ID (no fixed high-ID fingerprint band).
     */
    public static int allocateEntityId() {
        return ThreadLocalRandom.current().nextInt(10_000, 500_000_000);
    }

    /**
     * Allocate a randomized unused entity ID blended near an existing server entity ID
     * (e.g. the viewer's own entity ID), falling back to a wide random range if nearby IDs are busy.
     */
    public static int allocateEntityIdNear(int referenceEntityId, IntPredicate isIdInUse) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int i = 0; i < 24; i++) {
            int offset = rng.nextInt(-2048, 4096);
            if (offset == 0) continue;
            long raw = (long) referenceEntityId + offset;
            if (raw < 1 || raw > Integer.MAX_VALUE - 1) continue;
            int candidate = (int) raw;
            if (isIdInUse == null || !isIdInUse.test(candidate)) {
                return candidate;
            }
        }
        for (int i = 0; i < 24; i++) {
            int candidate = rng.nextInt(10_000, 500_000_000);
            if (isIdInUse == null || !isIdInUse.test(candidate)) {
                return candidate;
            }
        }
        return allocateEntityId();
    }

    /**
     * Generate a randomized off-screen candidate spawn point 12-24 blocks away
     * (outside the player's forward view cone, with varied angle and vertical offset).
     */
    public static SpawnCandidate randomSpawnCandidate(double px, double py, double pz, float playerYaw) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        double sign = rng.nextBoolean() ? 1.0 : -1.0;
        double relAngleDeg = sign * rng.nextDouble(65.0, 180.0);
        double worldRad = Math.toRadians(playerYaw + relAngleDeg);
        double dist = rng.nextDouble(11.0, 26.0);
        double tx = px - Math.sin(worldRad) * dist;
        double tz = pz + Math.cos(worldRad) * dist;
        double ty = py + rng.nextDouble(-4.0, 4.0);
        float yaw = rng.nextFloat(-180f, 180f);
        float pitch = rng.nextFloat(-18f, 18f);
        return new SpawnCandidate(tx, ty, tz, yaw, pitch);
    }

    public synchronized boolean canSpawn(long nowMs) {
        if (active) return false;
        long threshold = nextAllowedSpawnMs > -1_000_000L ? nextAllowedSpawnMs : (lastSpawnMs + SPAWN_COOLDOWN_MS);
        return nowMs >= threshold;
    }

    public synchronized void recordSpawn(int id, UUID uuid, double x, double y, double z, long nowMs) {
        recordSpawn(id, uuid, x, y, z, nowMs, LIFETIME_MS, SPAWN_COOLDOWN_MS, 1.2);
    }

    public synchronized void recordSpawnRandomized(int id, UUID uuid, double x, double y, double z, long nowMs, double aimHeightOffset) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        long lifetimeMs = rng.nextLong(5_000L, 9_500L);
        long cooldownMs = rng.nextLong(26_000L, 52_000L);
        recordSpawn(id, uuid, x, y, z, nowMs, lifetimeMs, cooldownMs, aimHeightOffset);
    }

    public synchronized void recordSpawn(
        int id, UUID uuid, double x, double y, double z,
        long nowMs, long lifetimeMs, long cooldownMs, double aimHeightOffset
    ) {
        this.active = true;
        this.entityId = id;
        this.entityUuid = uuid;
        this.bx = x;
        this.by = y;
        this.bz = z;
        this.aimHeightOffset = aimHeightOffset;
        this.spawnedAtMs = nowMs;
        this.expiresAtMs = nowMs + Math.max(1_000L, lifetimeMs);
        this.lastSpawnMs = nowMs;
        this.nextAllowedSpawnMs = nowMs + Math.max(1_000L, cooldownMs);
        this.currentYaw = ThreadLocalRandom.current().nextFloat(-180f, 180f);
        this.currentPitch = ThreadLocalRandom.current().nextFloat(-15f, 15f);
        this.nextLookUpdateMs = nowMs + ThreadLocalRandom.current().nextLong(700L, 1_600L);
        this.stareTicks = 0;
        this.countedStareThisSpawn = false;
    }

    /**
     * Periodically returns a subtle idle yaw/pitch update so smart clients cannot fingerprint
     * a completely frozen bait entity. Returns null when no update is due.
     */
    public synchronized float[] maybeNextIdleLook(long nowMs) {
        if (!active || nowMs < nextLookUpdateMs) {
            return null;
        }
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        currentYaw = FeatureSchema.wrapDegrees(currentYaw + rng.nextFloat(-35f, 35f));
        currentPitch = FeatureSchema.clamp(currentPitch + rng.nextFloat(-12f, 12f), -35f, 35f);
        nextLookUpdateMs = nowMs + rng.nextLong(700L, 1_800L);
        return new float[]{currentYaw, currentPitch};
    }

    /**
     * Returns entityId to despawn if expired, or -1 if still active / none.
     */
    public synchronized int pollExpired(long nowMs) {
        long exp = expiresAtMs > -1_000_000L ? expiresAtMs : (spawnedAtMs + LIFETIME_MS);
        if (active && nowMs >= exp) {
            int id = entityId;
            clearActive();
            return id;
        }
        return -1;
    }

    /**
     * Returns entityId to despawn immediately if active, or -1.
     */
    public synchronized int forceClear() {
        if (!active) return -1;
        int id = entityId;
        clearActive();
        return id;
    }

    /**
     * Check an incoming attack entityId. Direct attack on an invisible-behind-wall fake entity
     * is an instant high-confidence ESP/KillAura catch.
     */
    public synchronized String onAttack(int attackedEntityId) {
        return onAttack(attackedEntityId, true);
    }

    /**
     * Check an incoming attack entityId with live line-of-sight verification.
     * If the bait is no longer strictly occluded by solid blocks (e.g. after fast Wind Burst,
     * Lunge, or Elytra movement), clear it silently without alerting or adding ban evidence.
     */
    public synchronized String onAttack(int attackedEntityId, boolean occludedBySolidBlock) {
        if (!active || attackedEntityId != entityId) return null;
        clearActive();
        if (!occludedBySolidBlock) {
            return null;
        }
        totalAttackHits++;
        return String.format(Locale.ROOT, "HONEYPOT:ESP (attacked hidden bait entity, hits=%d)", totalAttackHits);
    }

    public synchronized boolean matchesActive(int id) {
        return active && entityId == id;
    }

    public synchronized double distanceSq(double x, double y, double z) {
        double dx = bx - x;
        double dy = by - y;
        double dz = bz - z;
        return dx * dx + dy * dy + dz * dz;
    }

    public synchronized double getX() { return bx; }
    public synchronized double getY() { return by; }
    public synchronized double getZ() { return bz; }

    /**
     * Check whether the player is tracking/aiming straight at the hidden bait entity through a wall.
     */
    public synchronized String onTickAim(double eyeX, double eyeY, double eyeZ, float yaw, float pitch) {
        if (!active || countedStareThisSpawn) return null;
        float ang = TargetMath.angleDeltaDegrees(eyeX, eyeY, eyeZ, yaw, pitch, bx, by + aimHeightOffset, bz);
        if (ang <= STARE_ANGLE_DEG) {
            stareTicks++;
            if (stareTicks >= 5) {
                countedStareThisSpawn = true;
                totalStareSpawns++;
                if (totalStareSpawns >= 2) {
                    return String.format(
                        Locale.ROOT,
                        "HONEYPOT:ESP (tracked hidden bait through wall, spawns=%d, ang=%.1f°)",
                        totalStareSpawns, ang
                    );
                }
            }
        } else {
            stareTicks = Math.max(0, stareTicks - 1);
        }
        return null;
    }

    public synchronized boolean isActive() { return active; }
    public synchronized int getEntityId() { return entityId; }

    private void clearActive() {
        active = false;
        entityId = -1;
        entityUuid = null;
        stareTicks = 0;
        countedStareThisSpawn = false;
    }
}
