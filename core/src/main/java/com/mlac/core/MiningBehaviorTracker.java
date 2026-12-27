package com.mlac.core;

import java.util.Locale;

/**
 * Behavioral X-Ray / CaveFinder / SeedCracker heuristic specialist.
 * Tracks blocks broken (not dropped items, so Fortune III never false-flags),
 * ignores cave-exposed ores (0 false positives for normal caving), deduplicates
 * adjacent ore blocks within the same vein, and alerts staff when a player
 * repeatedly tunnels straight into completely enclosed rare ore veins.
 */
public final class MiningBehaviorTracker {
    public enum BlockClass {
        OTHER,
        STONE_FILLER,    // stone, deepslate, netherrack, tuff, cobbled_deepslate
        RARE_DIAMOND,    // diamond_ore, deepslate_diamond_ore
        RARE_DEBRIS,     // ancient_debris
        RARE_EMERALD,    // emerald_ore, deepslate_emerald_ore
        UNCOMMON_GOLD    // gold_ore, deepslate_gold_ore
    }

    private static final long WINDOW_MS = 10 * 60 * 1000L; // 10-minute rolling window
    private static final long ALERT_COOLDOWN_MS = 30_000L;
    private static final int MAX_RECENT_VEINS = 24;
    private static final int VEIN_RADIUS_SQ = 25; // 5-block vein dedupe radius

    private long windowStartMs = 0L;
    private int stoneMined = 0;
    private int diamondMined = 0;
    private int debrisMined = 0;
    private int emeraldMined = 0;
    private int goldMined = 0;
    private int hiddenDiamondVeins = 0;
    private int hiddenDebrisVeins = 0;
    private int hiddenEmeraldVeins = 0;
    private int hiddenGoldVeins = 0;
    private int stoneSinceLastHiddenVein = 0;
    private int shortTunnelHiddenHits = 0;

    private final int[] veinX = new int[MAX_RECENT_VEINS];
    private final int[] veinY = new int[MAX_RECENT_VEINS];
    private final int[] veinZ = new int[MAX_RECENT_VEINS];
    private int veinHead = 0;
    private int veinCount = 0;

    private long lastAlertMs = -1_000_000L;

    /**
     * Record a mined block.
     *
     * @param cls         classified block type
     * @param x,y,z       block coordinates (for vein deduplication)
     * @param fullyHidden true if the block had ZERO air/liquid exposed faces when mining started
     * @param nowMs       current epoch ms
     * @return alert detail string if statistically suspicious, or null otherwise
     */
    public synchronized String onBlockMined(BlockClass cls, int x, int y, int z, boolean fullyHidden, long nowMs) {
        if (windowStartMs == 0L || (nowMs - windowStartMs) > WINDOW_MS) {
            resetWindow(nowMs);
        }

        if (cls == BlockClass.STONE_FILLER) {
            stoneMined++;
            stoneSinceLastHiddenVein++;
            return null;
        }
        if (cls == BlockClass.OTHER) {
            return null;
        }

        // Count block broken
        switch (cls) {
            case RARE_DIAMOND -> diamondMined++;
            case RARE_DEBRIS -> debrisMined++;
            case RARE_EMERALD -> emeraldMined++;
            case UNCOMMON_GOLD -> goldMined++;
            default -> {}
        }

        // Cave-exposed ores are completely ignored for hidden-vein scoring (zero caving FPs!)
        if (fullyHidden && !isNearRecentVein(x, y, z)) {
            recordVein(x, y, z);
            if (stoneSinceLastHiddenVein <= 24) {
                shortTunnelHiddenHits++;
            }
            stoneSinceLastHiddenVein = 0;
            switch (cls) {
                case RARE_DIAMOND -> hiddenDiamondVeins++;
                case RARE_DEBRIS -> hiddenDebrisVeins++;
                case RARE_EMERALD -> hiddenEmeraldVeins++;
                case UNCOMMON_GOLD -> hiddenGoldVeins++;
                default -> {}
            }
        }

        int rareHiddenVeins = hiddenDiamondVeins + hiddenDebrisVeins + hiddenEmeraldVeins;
        int totalHiddenVeins = rareHiddenVeins + hiddenGoldVeins;

        if ((nowMs - lastAlertMs) < ALERT_COOLDOWN_MS) {
            return null;
        }

        // Signal 1: Direct tunneling into >= 3 completely enclosed rare ore veins
        if (rareHiddenVeins >= 3 && shortTunnelHiddenHits >= 2) {
            lastAlertMs = nowMs;
            return String.format(
                Locale.ROOT,
                "XRAY (hiddenVeins=%d [dia=%d,deb=%d,eme=%d], shortHits=%d, stone=%d)",
                rareHiddenVeins, hiddenDiamondVeins, hiddenDebrisVeins, hiddenEmeraldVeins,
                shortTunnelHiddenHits, stoneMined
            );
        }

        // Signal 2: Direct tunneling into >= 4 hidden veins of any rare/gold ore with short stone gaps
        if (totalHiddenVeins >= 4 && shortTunnelHiddenHits >= 3) {
            lastAlertMs = nowMs;
            return String.format(
                Locale.ROOT,
                "XRAY (tunnelVeins=%d, shortHits=%d, stone=%d)",
                totalHiddenVeins, shortTunnelHiddenHits, stoneMined
            );
        }

        // Signal 3: Extreme diamond/debris-to-stone ratio when at least some ores were hidden
        if (stoneMined >= 40 && rareHiddenVeins >= 2) {
            double diaRatio = (double) diamondMined / stoneMined;
            double debRatio = (double) debrisMined / stoneMined;
            if ((diamondMined >= 8 && diaRatio >= 0.08) || (debrisMined >= 4 && debRatio >= 0.05)) {
                lastAlertMs = nowMs;
                return String.format(
                    Locale.ROOT,
                    "XRAY (ratio dia=%.2f%% [%d/%d], deb=%.2f%% [%d/%d], hiddenVeins=%d)",
                    diaRatio * 100.0, diamondMined, stoneMined,
                    debRatio * 100.0, debrisMined, stoneMined,
                    rareHiddenVeins
                );
            }
        }

        return null;
    }

    private boolean isNearRecentVein(int x, int y, int z) {
        for (int i = 0; i < veinCount; i++) {
            int dx = x - veinX[i];
            int dy = y - veinY[i];
            int dz = z - veinZ[i];
            if (dx * dx + dy * dy + dz * dz <= VEIN_RADIUS_SQ) {
                return true;
            }
        }
        return false;
    }

    private void recordVein(int x, int y, int z) {
        veinX[veinHead] = x;
        veinY[veinHead] = y;
        veinZ[veinHead] = z;
        veinHead = (veinHead + 1) % MAX_RECENT_VEINS;
        if (veinCount < MAX_RECENT_VEINS) veinCount++;
    }

    private void resetWindow(long nowMs) {
        windowStartMs = nowMs;
        stoneMined = 0;
        diamondMined = 0;
        debrisMined = 0;
        emeraldMined = 0;
        goldMined = 0;
        hiddenDiamondVeins = 0;
        hiddenDebrisVeins = 0;
        hiddenEmeraldVeins = 0;
        hiddenGoldVeins = 0;
        stoneSinceLastHiddenVein = 0;
        shortTunnelHiddenHits = 0;
        veinHead = 0;
        veinCount = 0;
    }
}
