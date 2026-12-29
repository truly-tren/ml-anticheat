package com.mlac.core;

import java.util.Locale;

/**
 * Long-horizon inventory automation specialist covering ChestStealer / LootMacro
 * and AutoTotem (instant post-pop or moving-inventory offhand swaps).
 *
 * Conservative fail-closed thresholds ensure fast legitimate players (including
 * Shift-Click dragging and manual totem re-equipping) never false-flag.
 */
public final class InventoryMacroDetector {
    private static final int CLICK_WINDOW = 8;
    private static final long SESSION_RESET_MS = 1_500L;
    private static final long ALERT_COOLDOWN_MS = 12_000L;
    private static final long TOTEM_POP_WINDOW_MS = 2_000L;

    // Container click timing ring (non-player containers, e.g. ChestStealer)
    private int lastContainerId = -1;
    private long lastClickMs = -1L;
    private final long[] clickGapsMs = new long[CLICK_WINDOW];
    private int gapHead = 0;
    private int gapCount = 0;

    // AutoTotem tracking
    private long lastTotemPopMs = -1_000_000L;
    private int fastTotemSwaps = 0;
    private int movingOffhandSwaps = 0;
    private long lastMovingOffhandMs = -1_000_000L;

    private long lastAlertMs = -1_000_000L;

    public synchronized void onTotemPop(long nowMs) {
        lastTotemPopMs = nowMs;
    }

    /**
     * Record a ServerboundContainerClickPacket.
     *
     * @param containerId    menu/container id (0 = player inventory)
     * @param slotNum        clicked slot index (45 = offhand in player inventory)
     * @param buttonNum      button index (40 = F/offhand swap key when SWAP)
     * @param quickMoveOrSwap true when QUICK_MOVE or SWAP
     * @param movingFast     true when player is moving/sprinting fast (impossible in vanilla open GUI)
     * @param pingMs         effective ping in ms
     * @param serverMspt     smoothed server MSPT
     * @param nowMs          monotonic/epoch ms
     */
    public synchronized String onContainerClick(
        int containerId,
        int slotNum,
        int buttonNum,
        boolean quickMoveOrSwap,
        boolean movingFast,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        return onContainerClick(containerId, slotNum, buttonNum, quickMoveOrSwap, movingFast, true, pingMs, serverMspt, nowMs);
    }

    /**
     * Record a ServerboundContainerClickPacket with explicit totem-item verification
     * so fast shield/food offhand swaps never count toward AUTO_TOTEM.
     */
    public synchronized String onContainerClick(
        int containerId,
        int slotNum,
        int buttonNum,
        boolean quickMoveOrSwap,
        boolean movingFast,
        boolean isTotemItem,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        if (pingMs > 250f || serverMspt > 65f) {
            resetClicks();
            return null;
        }

        // Track ChestStealer / LootMacro inside external containers
        if (containerId != 0 && quickMoveOrSwap) {
            if (containerId != lastContainerId || (lastClickMs > 0L && (nowMs - lastClickMs) > SESSION_RESET_MS)) {
                resetClicks();
                lastContainerId = containerId;
            }
            if (lastClickMs > 0L) {
                long gap = nowMs - lastClickMs;
                if (gap >= 0L && gap <= 400L) {
                    clickGapsMs[gapHead] = gap;
                    gapHead = (gapHead + 1) % CLICK_WINDOW;
                    if (gapCount < CLICK_WINDOW) gapCount++;
                }
            }
            lastClickMs = nowMs;

            if (gapCount >= 6 && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                double sum = 0.0;
                int sub45 = 0;
                for (int i = 0; i < gapCount; i++) {
                    sum += clickGapsMs[i];
                    if (clickGapsMs[i] <= 45L) sub45++;
                }
                double mean = sum / gapCount;
                double var = 0.0;
                for (int i = 0; i < gapCount; i++) {
                    double d = clickGapsMs[i] - mean;
                    var += d * d;
                }
                double std = Math.sqrt(var / gapCount);
                boolean blatantSpeed = sub45 >= 5 && mean <= 45.0;
                boolean roboticTiming = gapCount >= 8 && mean <= 90.0 && std <= 6.0;
                if (blatantSpeed || roboticTiming) {
                    lastAlertMs = nowMs;
                    resetClicks();
                    return String.format(
                        Locale.ROOT,
                        "CHEST_STEALER (mean=%.0fms, std=%.1fms, sub45=%d)",
                        mean, std, sub45
                    );
                }
            }
        } else if (containerId != lastContainerId) {
            resetClicks();
            lastContainerId = containerId;
        }

        // Track AutoTotem / InventoryMove offhand swaps in player inventory (must actually involve a totem)
        boolean targetsOffhand = (containerId == 0) && isTotemItem && (slotNum == 45 || buttonNum == 40);
        if (targetsOffhand) {
            long sincePop = nowMs - lastTotemPopMs;
            if (sincePop >= 0L && sincePop <= TOTEM_POP_WINDOW_MS) {
                lastTotemPopMs = -1_000_000L; // Consume once per pop
                if (sincePop <= 250L) {
                    fastTotemSwaps++;
                    if (fastTotemSwaps >= 2 && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                        lastAlertMs = nowMs;
                        int count = fastTotemSwaps;
                        fastTotemSwaps = 0;
                        return String.format(
                            Locale.ROOT,
                            "AUTO_TOTEM (post-pop swap=%dms, streak=%d)",
                            sincePop, count
                        );
                    }
                } else {
                    fastTotemSwaps = Math.max(0, fastTotemSwaps - 1);
                }
            }

            if (movingFast) {
                if (lastMovingOffhandMs > 0L && (nowMs - lastMovingOffhandMs) > 60_000L) {
                    movingOffhandSwaps = 0;
                }
                lastMovingOffhandMs = nowMs;
                movingOffhandSwaps++;
                if (movingOffhandSwaps >= 3 && (nowMs - lastAlertMs) >= ALERT_COOLDOWN_MS) {
                    lastAlertMs = nowMs;
                    int count = movingOffhandSwaps;
                    movingOffhandSwaps = 0;
                    return String.format(
                        Locale.ROOT,
                        "AUTO_TOTEM (moving-inventory offhand swaps=%d)",
                        count
                    );
                }
            }
        }

        return null;
    }

    public synchronized void reset() {
        resetClicks();
        lastTotemPopMs = -1_000_000L;
        fastTotemSwaps = 0;
        movingOffhandSwaps = 0;
        lastMovingOffhandMs = -1_000_000L;
        lastAlertMs = -1_000_000L;
    }

    private void resetClicks() {
        lastContainerId = -1;
        lastClickMs = -1L;
        gapHead = 0;
        gapCount = 0;
    }
}
