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
    private int exactCenterTicks = 0;
    private int cardinalYawTicks = 0;
    private int cardinalSnapTicks = 0;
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
    private int ultraStraightStreak = 0;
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

        // Check voxel-center alignment along either travel axis (0.5 ± 0.065, plus strict ± 0.015)
        double fracX = Math.abs(x - Math.floor(x) - 0.5);
        double fracZ = Math.abs(z - Math.floor(z) - 0.5);
        if (fracX <= 0.065 || fracZ <= 0.065) {
            centerAlignedTicks++;
        }
        if (fracX <= 0.015 || fracZ <= 0.015) {
            exactCenterTicks++;
        }

        // Check cardinal / 45-degree locked yaw (Baritone snaps to multiples of 45°)
        float mod45 = Math.abs(((yaw % 45.0f) + 45.0f) % 45.0f);
        boolean onCardinal = mod45 <= 0.8f || mod45 >= 44.2f;
        if (onCardinal) {
            cardinalYawTicks++;
            if (dYaw >= 20.0f && dPitch <= 0.05f) {
                cardinalSnapTicks++;
            }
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
        double exactCenterRatio = (double) exactCenterTicks / movingTicks;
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
        boolean exactCenterLocked = exactCenterRatio >= 0.90;
        boolean cardinalAndLocked = cardinalRatio >= 0.85 && pitchLockRatio >= 0.95 && zeroJitterRatio >= 0.90;
        boolean constantSpeed = speedMean >= 0.16 && speedStd <= 0.025;
        boolean linearTurn = nonZeroYawTicks >= 6 && yawStepStd <= 0.25 && pitchLockRatio >= 0.92;
        boolean roboticSnap = cardinalSnapTicks >= 1 && centerRatio >= 0.70 && pitchLockRatio >= 0.95;

        // Reset rolling counters for next 64-moving-tick evaluation
        sampleCount = 0;
        movingTicks = 0;
        centerAlignedTicks = 0;
        exactCenterTicks = 0;
        cardinalYawTicks = 0;
        cardinalSnapTicks = 0;
        pitchLockedTicks = 0;
        zeroJitterTicks = 0;
        speedSum = 0.0;
        speedSqSum = 0.0;
        nonZeroYawTicks = 0;
        yawStepSum = 0.0;
        yawStepSqSum = 0.0;

        // Active robotic turning (linear sweeps or exact 45/90° snaps) flags fast.
        boolean turnSuspicious = (centerLocked && linearTurn) || roboticSnap;
        // Hands-off straight walking (not moving crosshair at all) is completely normal for humans
        // walking tunnels/highways, so require sustained exact dead-center lock across ~19+ seconds.
        boolean straightSuspicious = exactCenterLocked && cardinalAndLocked && constantSpeed;

        if (turnSuspicious) {
            suspicionStreak++;
        } else {
            suspicionStreak = Math.max(0, suspicionStreak - 1);
        }
        if (straightSuspicious) {
            ultraStraightStreak++;
        } else {
            ultraStraightStreak = Math.max(0, ultraStraightStreak - 1);
        }

        if ((suspicionStreak >= 2 || ultraStraightStreak >= 6) && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
            lastAlertMs = nowMs;
            return String.format(
                Locale.ROOT,
                "BARITONE (center=%.0f%%, exact=%.0f%%, cardinal=%.0f%%, pitchLock=%.0f%%, speedStd=%.4f, yawStd=%.2f)",
                centerRatio * 100.0, exactCenterRatio * 100.0, cardinalRatio * 100.0,
                pitchLockRatio * 100.0, speedStd, yawStepStd
            );
        }
        return null;
    }

    public synchronized void reset() {
        sampleCount = 0;
        movingTicks = 0;
        centerAlignedTicks = 0;
        exactCenterTicks = 0;
        cardinalYawTicks = 0;
        cardinalSnapTicks = 0;
        pitchLockedTicks = 0;
        zeroJitterTicks = 0;
        speedSum = 0.0;
        speedSqSum = 0.0;
        nonZeroYawTicks = 0;
        yawStepSum = 0.0;
        yawStepSqSum = 0.0;
        suspicionStreak = 0;
        ultraStraightStreak = 0;
        initialized = false;
    }
}
