package com.mlac.core;

import java.util.Locale;

/**
 * Lightweight detector for automated/hacked attribute-swap macros:
 *   SetCarriedItem(A -> B) -> Attack -> SetCarriedItem(B -> A)
 *
 * Designed to avoid false positives on legitimate fast hotbar swapping (e.g. Mace/Axe/Sword PvP):
 * - Ignores swaps during high ping (> 250ms) or server MSPT spikes (> 65ms).
 * - Requires distinct round-trip attacks separated by >= 120ms so a single TCP lag burst counts once.
 * - Flags either repeated sub-8ms packet-sandwich swaps (4+ hits) OR robotic macro swaps
 *   (<= 65ms round-trip across 5+ hits with stddev <= 6ms).
 */
public final class AttributeSwapDetector {
    private static final double FAST_SWAP_MS = 8.0;
    private static final double MACRO_MAX_SWAP_MS = 65.0;
    private static final double JITTER_MAX_SWAP_MS = 28.0;
    private static final double PRE_ATTACK_MAX_MS = 60.0;
    private static final double MACRO_MAX_STDDEV_MS = 6.0;
    private static final long MIN_ATTACK_GAP_NS = 120_000_000L; // 120ms
    private static final long ALERT_COOLDOWN_MS = 10_000L;
    private static final int FAST_STREAK_REQUIRED = 4;
    private static final int MACRO_WINDOW = 5;
    private static final int JITTER_WINDOW = 8;
    private static final int JITTER_FAST_REQUIRED = 7;

    private int currentSlot = -1;
    private int preSwapSlot = -1;
    private int activeSwapSlot = -1;
    private long swapToNs = -1L;
    private long attackNs = -1L;
    private boolean awaitingReturn = false;

    private int fastStreak = 0;
    private long lastCountedAttackNs = -1L;
    private long lastFastHitMs = -1_000_000L;

    private final double[] macroTimesMs = new double[MACRO_WINDOW];
    private int macroHead = 0;
    private int macroCount = 0;
    private final double[] jitterTimesMs = new double[JITTER_WINDOW];
    private int jitterHead = 0;
    private int jitterCount = 0;
    private long lastAlertMs = -1_000_000L;

    /**
     * Record a clientbound/serverbound hotbar slot change (ServerboundSetCarriedItemPacket).
     *
     * @return alert detail string if automated attribute swapping is detected, or null otherwise
     */
    public synchronized String onSlotChange(int newSlot, long nowNs, float pingMs, float serverMspt) {
        if (newSlot < 0 || newSlot > 8) return null;

        if (pingMs > 250f || serverMspt > 65f) {
            awaitingReturn = false;
            swapToNs = -1L;
            currentSlot = newSlot;
            return null;
        }

        if (currentSlot == newSlot) {
            return null;
        }

        long nowMs = nowNs / 1_000_000L;
        if (lastFastHitMs > 0 && (nowMs - lastFastHitMs) > 20_000L) {
            fastStreak = 0;
            macroCount = 0;
            macroHead = 0;
            jitterCount = 0;
            jitterHead = 0;
        }

        String alert = null;
        if (awaitingReturn && newSlot == preSwapSlot && activeSwapSlot != preSwapSlot && swapToNs > 0L && attackNs >= swapToNs) {
            double totalMs = (nowNs - swapToNs) / 1_000_000.0;
            awaitingReturn = false;
            swapToNs = -1L;

            if (totalMs >= 0.0 && totalMs <= MACRO_MAX_SWAP_MS
                && (lastCountedAttackNs < 0L || (attackNs - lastCountedAttackNs) >= MIN_ATTACK_GAP_NS)) {
                lastCountedAttackNs = attackNs;
                lastFastHitMs = nowMs;

                // Path 1: Ultra-tight 0-tick packet-sandwich swap (humanly impossible repeatedly)
                if (totalMs <= FAST_SWAP_MS) {
                    fastStreak++;
                    if (fastStreak >= FAST_STREAK_REQUIRED && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                        lastAlertMs = nowMs;
                        alert = String.format(
                            Locale.ROOT,
                            "ATTR_SWAP (packet-sandwich streak=%d, dt=%.1fms, %d->%d->%d)",
                            fastStreak, totalMs, preSwapSlot, activeSwapSlot, newSlot
                        );
                        fastStreak = 0;
                    }
                } else {
                    fastStreak = Math.max(0, fastStreak - 1);
                }

                // Path 2: Consistent low-variance macro round-trip timing
                macroTimesMs[macroHead] = totalMs;
                macroHead = (macroHead + 1) % MACRO_WINDOW;
                if (macroCount < MACRO_WINDOW) macroCount++;

                if (alert == null && macroCount == MACRO_WINDOW && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                    double mean = 0.0;
                    for (double v : macroTimesMs) mean += v;
                    mean /= MACRO_WINDOW;
                    double var = 0.0;
                    for (double v : macroTimesMs) {
                        double d = v - mean;
                        var += d * d;
                    }
                    double stddev = Math.sqrt(var / MACRO_WINDOW);
                    if (stddev <= MACRO_MAX_STDDEV_MS && mean <= 45.0) {
                        lastAlertMs = nowMs;
                        alert = String.format(
                            Locale.ROOT,
                            "ATTR_SWAP (macro-timing mean=%.1fms std=%.1fms, %d->%d->%d)",
                            mean, stddev, preSwapSlot, activeSwapSlot, newSlot
                        );
                        macroCount = 0;
                        macroHead = 0;
                    }
                }

                // Path 3: Jittered macro (random delay added, still repeatedly faster than human round-trip)
                jitterTimesMs[jitterHead] = totalMs;
                jitterHead = (jitterHead + 1) % JITTER_WINDOW;
                if (jitterCount < JITTER_WINDOW) jitterCount++;

                if (alert == null && jitterCount == JITTER_WINDOW && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                    int fastHits = 0;
                    double sum = 0.0;
                    for (double v : jitterTimesMs) {
                        sum += v;
                        if (v <= JITTER_MAX_SWAP_MS) fastHits++;
                    }
                    if (fastHits >= JITTER_FAST_REQUIRED) {
                        lastAlertMs = nowMs;
                        alert = String.format(
                            Locale.ROOT,
                            "ATTR_SWAP (jittered-macro %d/%d <= %.0fms, mean=%.1fms, %d->%d->%d)",
                            fastHits, JITTER_WINDOW, JITTER_MAX_SWAP_MS, sum / JITTER_WINDOW,
                            preSwapSlot, activeSwapSlot, newSlot
                        );
                        jitterCount = 0;
                        jitterHead = 0;
                    }
                }
            }
        } else if (currentSlot >= 0) {
            preSwapSlot = currentSlot;
            activeSwapSlot = newSlot;
            swapToNs = nowNs;
            attackNs = -1L;
            awaitingReturn = false;
        }

        currentSlot = newSlot;
        return alert;
    }

    /**
     * Record an attack packet (ServerboundAttackPacket) arriving in wire order.
     */
    public synchronized void onAttack(long nowNs, float pingMs, float serverMspt) {
        if (pingMs > 250f || serverMspt > 65f) {
            awaitingReturn = false;
            swapToNs = -1L;
            return;
        }
        if (swapToNs > 0L && currentSlot == activeSwapSlot && activeSwapSlot != preSwapSlot) {
            double preMs = (nowNs - swapToNs) / 1_000_000.0;
            if (preMs >= 0.0 && preMs <= PRE_ATTACK_MAX_MS) {
                attackNs = nowNs;
                awaitingReturn = true;
            }
        }
    }

    public synchronized void reset() {
        currentSlot = -1;
        preSwapSlot = -1;
        activeSwapSlot = -1;
        swapToNs = -1L;
        attackNs = -1L;
        awaitingReturn = false;
        fastStreak = 0;
        lastCountedAttackNs = -1L;
        macroHead = 0;
        macroCount = 0;
        jitterHead = 0;
        jitterCount = 0;
    }
}
