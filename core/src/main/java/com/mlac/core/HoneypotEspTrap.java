package com.mlac.core;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-lag Honeypot ESP / KillAura / Wallhack bait entity tracker.
 *
 * Places at most 1 fake client-side entity (synthetic high entity ID, never added to the real world)
 * strictly behind a solid occluding wall 14-22 blocks from the player for ~6 seconds:
 * - Invisible to legitimate players (no Tab-List flash, no real entity, short lifetime).
 * - Attacking the fake entity ID is 100% mathematical KillAura / through-wall ESP proof.
 * - Tracking/staring straight at the hidden entity (<4.5 deg) across separate spawns flags ESP/Tracers.
 */
public final class HoneypotEspTrap {
    private static final AtomicInteger NEXT_ENTITY_ID = new AtomicInteger(1_900_000_000);
    public static final long SPAWN_COOLDOWN_MS = 35_000L;
    public static final long LIFETIME_MS = 6_000L;
    public static final float STARE_ANGLE_DEG = 4.5f;

    private boolean active = false;
    private int entityId = -1;
    private UUID entityUuid = null;
    private double bx, by, bz;
    private long spawnedAtMs = -1_000_000L;
    private long lastSpawnMs = -1_000_000L;

    private int stareTicks = 0;
    private boolean countedStareThisSpawn = false;
    private int totalStareSpawns = 0;
    private int totalAttackHits = 0;

    public static int allocateEntityId() {
        int id = NEXT_ENTITY_ID.incrementAndGet();
        if (id >= 2_000_000_000 || id < 1_900_000_000) {
            NEXT_ENTITY_ID.set(1_900_000_001);
            return 1_900_000_001;
        }
        return id;
    }

    public synchronized boolean canSpawn(long nowMs) {
        return !active && (nowMs - lastSpawnMs) >= SPAWN_COOLDOWN_MS;
    }

    public synchronized void recordSpawn(int id, UUID uuid, double x, double y, double z, long nowMs) {
        this.active = true;
        this.entityId = id;
        this.entityUuid = uuid;
        this.bx = x;
        this.by = y;
        this.bz = z;
        this.spawnedAtMs = nowMs;
        this.lastSpawnMs = nowMs;
        this.stareTicks = 0;
        this.countedStareThisSpawn = false;
    }

    /**
     * Returns entityId to despawn if expired, or -1 if still active / none.
     */
    public synchronized int pollExpired(long nowMs) {
        if (active && (nowMs - spawnedAtMs) >= LIFETIME_MS) {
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
        float ang = TargetMath.angleDeltaDegrees(eyeX, eyeY, eyeZ, yaw, pitch, bx, by + 1.2, bz);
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
