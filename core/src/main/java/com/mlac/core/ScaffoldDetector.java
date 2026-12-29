package com.mlac.core;

import java.util.Locale;

/**
 * Long-horizon (10-30s) Scaffold / automated bridging specialist.
 *
 * Focuses on sustained unsneaked bridge chains placed directly below the player:
 * <ul>
 *   <li>Path 1: Zero-sneak robotic-rhythm bridging (>= 10 blocks, high speed, ultra-low timing stddev).</li>
 *   <li>Path 2: Sustained steep downward pitch lock (>= 73 deg) while unsneaked bridging (>= 8 blocks).</li>
 * </ul>
 * Conservative fail-closed gates ignore high ping (> 250ms), server lag (> 65ms MSPT),
 * liquids, gliding, vehicles, upward pillaring, and normal Ninja/SpeedBridging (which uses sneak).
 */
public final class ScaffoldDetector {
    private static final int MAX_SAMPLES = 12;
    private static final long RESET_GAP_MS = 1_600L;
    private static final long ALERT_COOLDOWN_MS = 12_000L;
    private static final int RHYTHM_MIN_BLOCKS = 10;
    private static final int PITCH_LOCK_MIN_BLOCKS = 8;

    private final long[] placeIntervalsMs = new long[MAX_SAMPLES];
    private int intervalHead = 0;
    private int intervalCount = 0;

    private long lastBridgePlaceMs = -1L;
    private double lastPx = 0.0, lastPz = 0.0;
    private boolean hasLastPos = false;
    private int consecutiveUnsneakedBridge = 0;
    private int steepPitchBridgeStreak = 0;
    private long lastAlertMs = -1_000_000L;

    public synchronized String onBlockPlace(
        int blockX, int blockY, int blockZ,
        double px, double py, double pz,
        float pitch,
        boolean sneaking,
        boolean inLiquid,
        boolean isGliding,
        boolean isVehicle,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        if (pingMs > 250f || serverMspt > 65f || inLiquid || isGliding || isVehicle) {
            resetChain();
            return null;
        }

        // Only evaluate horizontal bridging placements strictly beneath player feet
        int feetY = (int) Math.floor(py) - 1;
        double dxBlock = Math.abs((blockX + 0.5) - px);
        double dzBlock = Math.abs((blockZ + 0.5) - pz);
        boolean isBridgeBlock = (blockY == feetY) && (dxBlock <= 2.2 && dzBlock <= 2.2) && (dxBlock >= 0.35 || dzBlock >= 0.35);
        if (!isBridgeBlock) {
            return null;
        }

        if (lastBridgePlaceMs > 0L && (nowMs - lastBridgePlaceMs) > RESET_GAP_MS) {
            resetChain();
        }

        double horizMoved = hasLastPos ? Math.hypot(px - lastPx, pz - lastPz) : 0.0;
        lastPx = px;
        lastPz = pz;
        hasLastPos = true;

        long dt = lastBridgePlaceMs > 0L ? (nowMs - lastBridgePlaceMs) : -1L;
        lastBridgePlaceMs = nowMs;

        // Sneaking players (legit Ninja/SpeedBridge) break the unsneaked bot chain immediately
        if (sneaking) {
            consecutiveUnsneakedBridge = 0;
            steepPitchBridgeStreak = 0;
            intervalCount = 0;
            intervalHead = 0;
            return null;
        }

        consecutiveUnsneakedBridge++;
        if (pitch >= 73.0f && horizMoved >= 0.16) {
            steepPitchBridgeStreak++;
        } else {
            steepPitchBridgeStreak = Math.max(0, steepPitchBridgeStreak - 1);
        }

        if (dt >= 40L && dt <= 600L) {
            placeIntervalsMs[intervalHead] = dt;
            intervalHead = (intervalHead + 1) % MAX_SAMPLES;
            if (intervalCount < MAX_SAMPLES) intervalCount++;
        }

        if ((nowMs - lastAlertMs) < ALERT_COOLDOWN_MS) {
            return null;
        }

        // Path 1: Zero-sneak robotic-rhythm bridging (sustained >= 10 blocks)
        if (consecutiveUnsneakedBridge >= RHYTHM_MIN_BLOCKS && intervalCount >= 8) {
            double sum = 0.0;
            for (int i = 0; i < intervalCount; i++) {
                sum += placeIntervalsMs[i];
            }
            double mean = sum / intervalCount;
            double var = 0.0;
            for (int i = 0; i < intervalCount; i++) {
                double d = placeIntervalsMs[i] - mean;
                var += d * d;
            }
            double std = Math.sqrt(var / intervalCount);
            if (mean <= 320.0 && std <= 18.0) {
                lastAlertMs = nowMs;
                int blocks = consecutiveUnsneakedBridge;
                resetChain();
                return String.format(
                    Locale.ROOT,
                    "SCAFFOLD (zero-sneak rhythm blocks=%d, mean=%.0fms, std=%.1fms)",
                    blocks, mean, std
                );
            }
        }

        // Path 2: Sustained steep downward pitch lock while unsneaked bridging
        if (steepPitchBridgeStreak >= PITCH_LOCK_MIN_BLOCKS && consecutiveUnsneakedBridge >= PITCH_LOCK_MIN_BLOCKS) {
            lastAlertMs = nowMs;
            int blocks = steepPitchBridgeStreak;
            resetChain();
            return String.format(
                Locale.ROOT,
                "SCAFFOLD (unsneaked pitch-lock blocks=%d, pitch=%.1f°)",
                blocks, pitch
            );
        }

        return null;
    }

    public synchronized void reset() {
        resetChain();
        lastAlertMs = -1_000_000L;
    }

    private void resetChain() {
        intervalHead = 0;
        intervalCount = 0;
        lastBridgePlaceMs = -1L;
        hasLastPos = false;
        consecutiveUnsneakedBridge = 0;
        steepPitchBridgeStreak = 0;
    }
}
