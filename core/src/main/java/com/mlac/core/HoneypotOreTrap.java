package com.mlac.core;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Zero-lag targeted Honeypot Bait-Ore X-Ray trap.
 * Tracks at most 2 fake client-side ores per underground mining player (no real world edits!).
 * - When a player breaks an ADJACENT block next to a bait ore, the caller restores the real
 *   stone block immediately so a lucky legitimate strip-miner just sees normal stone.
 * - When a player directly mines a bait ore itself (having turned off-axis straight to it),
 *   we restore the real block AND emit a high-confidence [HONEYPOT:XRAY] alert.
 */
public final class HoneypotOreTrap {
    public static final int MAX_ACTIVE_PER_PLAYER = 3;
    public static final long PLACE_COOLDOWN_MS = 12_000L;
    public static final double MAX_KEEP_DISTANCE_SQ = 32.0 * 32.0;

    public static final class BaitOre {
        public final int x, y, z;
        public final String oreName;
        public final long placedMs;
        public final boolean hasTunnelRef;
        public final double originX, originZ;
        public final double fwdX, fwdZ;

        public BaitOre(
            int x, int y, int z, String oreName, long placedMs,
            boolean hasTunnelRef, double originX, double originZ, double fwdX, double fwdZ
        ) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.oreName = oreName;
            this.placedMs = placedMs;
            this.hasTunnelRef = hasTunnelRef;
            this.originX = originX;
            this.originZ = originZ;
            this.fwdX = fwdX;
            this.fwdZ = fwdZ;
        }

        /**
         * Returns true if breaking a neighbor at (bx, bz) indicates the player deviated off
         * their original straight tunnel line to dig toward this buried off-axis bait ore.
         */
        boolean isOffAxisApproach(int bx, int bz) {
            if (!hasTunnelRef) return false;
            // Perpendicular distance from original tunnel ray to the bait ore vs. the broken neighbor
            double rightX = -fwdZ;
            double rightZ = fwdX;
            double baitLat = Math.abs((x + 0.5 - originX) * rightX + (z + 0.5 - originZ) * rightZ);
            double breakLat = Math.abs((bx + 0.5 - originX) * rightX + (bz + 0.5 - originZ) * rightZ);
            // Only keep the bait armed when it was placed clearly off-axis (>= 3.0b)
            // and the player actually steered sideways toward it (breakLat close to baitLat).
            return baitLat >= 3.0 && breakLat >= (baitLat - 1.75);
        }
    }

    public record MineReaction(
        String alertDetail,
        List<int[]> positionsToRestore
    ) {
        public static final MineReaction NONE = new MineReaction(null, List.of());
    }

    private final List<BaitOre> active = new ArrayList<>(MAX_ACTIVE_PER_PLAYER);
    private long lastPlaceMs = -1_000_000L;
    private int totalHits = 0;

    public synchronized boolean canPlace(long nowMs, double playerX, double playerY, double playerZ) {
        // Prune baits the player moved far away from
        active.removeIf(b -> distSq(b.x + 0.5, b.y + 0.5, b.z + 0.5, playerX, playerY, playerZ) > MAX_KEEP_DISTANCE_SQ);
        return active.size() < MAX_ACTIVE_PER_PLAYER && (nowMs - lastPlaceMs) >= PLACE_COOLDOWN_MS;
    }

    public synchronized void recordPlaced(int x, int y, int z, String oreName, long nowMs) {
        recordPlacedInternal(x, y, z, oreName, nowMs, false, 0.0, 0.0, 0.0, 0.0);
    }

    public synchronized void recordPlaced(
        int x, int y, int z, String oreName, long nowMs,
        double originX, double originZ, double fwdX, double fwdZ
    ) {
        recordPlacedInternal(x, y, z, oreName, nowMs, true, originX, originZ, fwdX, fwdZ);
    }

    private void recordPlacedInternal(
        int x, int y, int z, String oreName, long nowMs,
        boolean hasTunnelRef, double originX, double originZ, double fwdX, double fwdZ
    ) {
        for (BaitOre b : active) {
            if (b.x == x && b.y == y && b.z == z) return;
        }
        if (active.size() >= MAX_ACTIVE_PER_PLAYER) {
            active.remove(0);
        }
        active.add(new BaitOre(x, y, z, oreName, nowMs, hasTunnelRef, originX, originZ, fwdX, fwdZ));
        lastPlaceMs = nowMs;
    }

    /**
     * Check whether a started block break either DIRECTLY hits a fake bait ore (X-Ray catch!)
     * or exposes one by breaking an adjacent block:
     * - If the player steered off-axis straight toward an off-axis buried bait ore, keep the trap
     *   armed so their follow-up click on the bait ore catches them red-handed.
     * - Otherwise (straight-line strip miner grazing it), restore real stone silently.
     */
    public synchronized MineReaction onStartBreak(int bx, int by, int bz) {
        if (active.isEmpty()) return MineReaction.NONE;

        List<int[]> toRestore = null;
        String alert = null;

        Iterator<BaitOre> it = active.iterator();
        while (it.hasNext()) {
            BaitOre b = it.next();
            int manhattan = Math.abs(bx - b.x) + Math.abs(by - b.y) + Math.abs(bz - b.z);
            if (manhattan == 0) {
                // Direct hit on the fake buried ore!
                it.remove();
                totalHits++;
                if (toRestore == null) toRestore = new ArrayList<>(2);
                toRestore.add(new int[]{b.x, b.y, b.z});
                String conf = totalHits >= 2 ? "CONFIRMED" : "SUSPECT";
                alert = String.format(
                    Locale.ROOT,
                    "HONEYPOT:XRAY (%s, hit fake %s at %d,%d,%d, hits=%d)",
                    conf, b.oreName, b.x, b.y, b.z, totalHits
                );
            } else if (manhattan == 1) {
                if (b.isOffAxisApproach(bx, bz)) {
                    // Player deviated off their tunnel straight into the hidden bait ore:
                    // keep it armed so their very next hit (manhattan == 0) flags them.
                    continue;
                }
                // Straight-line lucky miner grazing edge -> reveal real stone seamlessly
                it.remove();
                if (toRestore == null) toRestore = new ArrayList<>(2);
                toRestore.add(new int[]{b.x, b.y, b.z});
            }
        }

        if (alert == null && toRestore == null) return MineReaction.NONE;
        return new MineReaction(alert, toRestore != null ? toRestore : List.of());
    }

    public synchronized List<int[]> drainAll() {
        if (active.isEmpty()) return List.of();
        List<int[]> out = new ArrayList<>(active.size());
        for (BaitOre b : active) {
            out.add(new int[]{b.x, b.y, b.z});
        }
        active.clear();
        return out;
    }

    public synchronized int activeCount() {
        return active.size();
    }

    public synchronized int getTotalHits() {
        return totalHits;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return dx * dx + dy * dy + dz * dz;
    }
}
