package com.mlac.core;

import java.util.Locale;

/**
 * Lightweight Baritone / automated pathing & tunneling specialist.
 * Tracks voxel-center alignment, cardinal yaw lock, pitch lock, low-variance
 * step speed, and low-entropy angular sweeps across consecutive ticks.
 * Uses a decaying streak so normal players holding W straight down a tunnel never false-flag.
 */
public final class BaritoneDetector {
    private static final int WINDOW = 64;
    private static final long ALERT_COOLDOWN_MS = 10_000L;

    private int sampleCount = 0;
    private int movingTicks = 0;
    private int centerAlignedTicks = 0;
    private int cardinalYawTicks = 0;
    private int pitchLockedTicks = 0;
    private int zeroJitterTicks = 0;
    private double speedSum = 0.0;
    private double speedSqSum = 0.0;
    private int nonZeroYawTicks = 0;
    private double yawStepSum = 0.0;
    private double yawStepSqSum = 0.0;

    private double lastX = 0.0;
    private double lastZ = 0.0;
    private float lastYaw = 0f;
    private float lastPitch = 0f;
    private boolean initialized = false;

    private int suspicionStreak = 0;
    private long lastAlertMs = -1_000_000L;

    public synchronized String tick(
        double x, double z,
        float yaw, float pitch,
        double horizSpeedHint,
        boolean onGround,
        boolean inLiquid,
        boolean isGliding,
        boolean isVehicle,
        long nowMs
    ) {
        if (inLiquid || isGliding || isVehicle || !onGround) {
            lastX = x;
            lastZ = z;
            return null;
        }
        if (!initialized) {
            lastX = x;
            lastZ = z;
            lastYaw = yaw;
            lastPitch = pitch;
            initialized = true;
            return null;
        }

        double computedSpeed = Math.hypot(x - lastX, z - lastZ);
        double horizSpeed = computedSpeed > 1e-5 ? computedSpeed : horizSpeedHint;
        lastX = x;
        lastZ = z;

        float dYaw = Math.abs(FeatureSchema.wrapDegrees(yaw - lastYaw));
        float dPitch = Math.abs(pitch - lastPitch);
        lastYaw = yaw;
        lastPitch = pitch;

        // Ignore idle players and teleports
        if (horizSpeed < 0.08 || horizSpeed > 3.0) {
            return null;
        }

        movingTicks++;
        speedSum += horizSpeed;
        speedSqSum += horizSpeed * horizSpeed;

        // Check voxel-center alignment along either travel axis (0.5 ± 0.065)
        double fracX = Math.abs(x - Math.floor(x) - 0.5);
        double fracZ = Math.abs(z - Math.floor(z) - 0.5);
        if (fracX <= 0.065 || fracZ <= 0.065) {
            centerAlignedTicks++;
        }

        // Check cardinal / 45-degree locked yaw (Baritone snaps to multiples of 45°)
        float mod45 = Math.abs(((yaw % 45.0f) + 45.0f) % 45.0f);
        if (mod45 <= 0.8f || mod45 >= 44.2f) {
            cardinalYawTicks++;
        }

        // Check robotic pitch lock
        if (dPitch <= 0.01f) {
            pitchLockedTicks++;
        }

        // Zero micro-jitter on both axes while moving
        if (dYaw <= 0.001f && dPitch <= 0.001f) {
            zeroJitterTicks++;
        }

        if (dYaw > 0.25f) {
            nonZeroYawTicks++;
            yawStepSum += dYaw;
            yawStepSqSum += dYaw * dYaw;
        }

        sampleCount++;
        if (sampleCount < WINDOW) {
            return null;
        }

        double centerRatio = (double) centerAlignedTicks / movingTicks;
        double cardinalRatio = (double) cardinalYawTicks / movingTicks;
        double pitchLockRatio = (double) pitchLockedTicks / movingTicks;
        double zeroJitterRatio = (double) zeroJitterTicks / movingTicks;
        double speedMean = speedSum / movingTicks;
        double speedVar = Math.max(0.0, (speedSqSum / movingTicks) - speedMean * speedMean);
        double speedStd = Math.sqrt(speedVar);

        double yawStepStd = 99.0;
        if (nonZeroYawTicks >= 6) {
            double ym = yawStepSum / nonZeroYawTicks;
            yawStepStd = Math.sqrt(Math.max(0.0, (yawStepSqSum / nonZeroYawTicks) - ym * ym));
        }

        boolean centerLocked = centerRatio >= 0.85;
        boolean cardinalAndLocked = cardinalRatio >= 0.80 && pitchLockRatio >= 0.90 && zeroJitterRatio >= 0.70;
        boolean constantSpeed = speedMean >= 0.16 && speedStd <= 0.025;
        boolean linearTurn = nonZeroYawTicks >= 6 && yawStepStd <= 0.25 && pitchLockRatio >= 0.92;
        boolean ultraRobotic = centerLocked && cardinalRatio >= 0.85 && pitchLockRatio >= 0.95 && zeroJitterRatio >= 0.90;

        // Reset rolling counters for next 64-moving-tick evaluation
        sampleCount = 0;
        movingTicks = 0;
        centerAlignedTicks = 0;
        cardinalYawTicks = 0;
        pitchLockedTicks = 0;
        zeroJitterTicks = 0;
        speedSum = 0.0;
        speedSqSum = 0.0;
        nonZeroYawTicks = 0;
        yawStepSum = 0.0;
        yawStepSqSum = 0.0;

        boolean suspicious = ultraRobotic
            || (centerLocked && cardinalAndLocked && constantSpeed)
            || (centerLocked && linearTurn)
            || (cardinalAndLocked && constantSpeed && centerRatio >= 0.70);

        if (suspicious) {
            suspicionStreak++;
            if (suspicionStreak >= 2 && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                lastAlertMs = nowMs;
                return String.format(
                    Locale.ROOT,
                    "BARITONE (center=%.0f%%, cardinal=%.0f%%, pitchLock=%.0f%%, speedStd=%.4f, yawStd=%.2f)",
                    centerRatio * 100.0, cardinalRatio * 100.0, pitchLockRatio * 100.0, speedStd, yawStepStd
                );
            }
        } else {
            suspicionStreak = Math.max(0, suspicionStreak - 1);
        }
        return null;
    }

    public synchronized void reset() {
        sampleCount = 0;
        movingTicks = 0;
        centerAlignedTicks = 0;
        cardinalYawTicks = 0;
        pitchLockedTicks = 0;
        zeroJitterTicks = 0;
        speedSum = 0.0;
        speedSqSum = 0.0;
        nonZeroYawTicks = 0;
        yawStepSum = 0.0;
        yawStepSqSum = 0.0;
        suspicionStreak = 0;
        initialized = false;
    }
}
