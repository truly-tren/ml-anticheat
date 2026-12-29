package com.mlac.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Zero-lag targeted Honeypot Bait-Ore X-Ray trap.
 *
 * Scatters multiple natural-looking multi-block fake client-side ore veins
 * (no real world edits!) well ahead/around underground players (16–52 blocks away,
 * strictly inside already-loaded chunks with all 6 faces occluded):
 * - Adapts ore selection to what the player is actually mining, dimension, and Y-level.
 * - Counts at most ONE hit per entire vein (never double-counts multiple blocks in one vein).
 * - Restores real stone silently when a straight-line miner grazes an edge; keeps the
 *   vein armed when approached off-axis so the direct hit catches X-Ray red-handed.
 */
public final class HoneypotOreTrap {
    public static final int MAX_ACTIVE_VEINS_PER_PLAYER = 16;
    public static final long PLACE_COOLDOWN_MS = 3_000L;
    public static final double MIN_SPAWN_DISTANCE = 20.0;
    public static final double MAX_SPAWN_DISTANCE = 52.0;
    public static final double MIN_VEIN_SEPARATION_SQ = 12.0 * 12.0;
    public static final double MAX_KEEP_DISTANCE_SQ = 192.0 * 192.0;

    private static final long ORE_PREF_WINDOW_MS = 5 * 60_000L;
    private static final int MAX_SEEDED_CHUNKS = 128;

    public static final class BaitVein {
        public final List<int[]> blocks;
        public final int anchorX, anchorY, anchorZ;
        public final String oreName;
        public final long placedMs;
        public final boolean hasTunnelRef;
        public final double originX, originZ;
        public final double fwdX, fwdZ;
        public boolean hitRecorded = false;

        public BaitVein(
            List<int[]> blocks, String oreName, long placedMs,
            boolean hasTunnelRef, double originX, double originZ, double fwdX, double fwdZ
        ) {
            this.blocks = blocks;
            int[] first = blocks.get(0);
            this.anchorX = first[0];
            this.anchorY = first[1];
            this.anchorZ = first[2];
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
         * their original straight tunnel line to dig toward this buried off-axis bait vein.
         */
        boolean isOffAxisApproach(int bx, int bz) {
            if (!hasTunnelRef) return false;
            double rightX = -fwdZ;
            double rightZ = fwdX;
            double baitLat = Math.abs((anchorX + 0.5 - originX) * rightX + (anchorZ + 0.5 - originZ) * rightZ);
            double breakLat = Math.abs((bx + 0.5 - originX) * rightX + (bz + 0.5 - originZ) * rightZ);
            return baitLat >= 3.0 && breakLat >= (baitLat - 1.75);
        }
    }

    public record MineReaction(
        String alertDetail,
        List<int[]> positionsToRestore
    ) {
        public static final MineReaction NONE = new MineReaction(null, List.of());
    }

    private final List<BaitVein> active = new ArrayList<>(MAX_ACTIVE_VEINS_PER_PLAYER);
    private final Map<String, Integer> recentOreCounts = new HashMap<>();
    private final long[] seededChunks = new long[MAX_SEEDED_CHUNKS];
    private int seededCursor = 0;
    private int seededCount = 0;

    private long oreWindowStartMs = 0L;
    private long lastPlaceMs = -1_000_000L;
    private int totalHits = 0;

    public synchronized boolean canPlace(long nowMs, double playerX, double playerY, double playerZ) {
        active.removeIf(v -> distSq(v.anchorX + 0.5, v.anchorY + 0.5, v.anchorZ + 0.5, playerX, playerY, playerZ) > MAX_KEEP_DISTANCE_SQ);
        return active.size() < MAX_ACTIVE_VEINS_PER_PLAYER && (nowMs - lastPlaceMs) >= PLACE_COOLDOWN_MS;
    }

    /**
     * Checks whether a newly sent chunk packet is eligible for zero-pop-in bait injection.
     * Prunes distant veins and enforces minimum distance from the player.
     */
    public synchronized boolean canInjectChunk(int chunkX, int chunkZ, double playerX, double playerY, double playerZ) {
        active.removeIf(v -> distSq(v.anchorX + 0.5, v.anchorY + 0.5, v.anchorZ + 0.5, playerX, playerY, playerZ) > MAX_KEEP_DISTANCE_SQ);
        if (active.size() >= MAX_ACTIVE_VEINS_PER_PLAYER) return false;
        if (hasSeededChunk(chunkX, chunkZ)) return false;
        double centerX = (chunkX << 4) + 8.0;
        double centerZ = (chunkZ << 4) + 8.0;
        double dx = centerX - playerX;
        double dz = centerZ - playerZ;
        return (dx * dx + dz * dz) >= (MIN_SPAWN_DISTANCE * MIN_SPAWN_DISTANCE);
    }

    public synchronized boolean isTooCloseToExistingVein(int x, int y, int z) {
        for (BaitVein v : active) {
            if (distSq(v.anchorX, v.anchorY, v.anchorZ, x, y, z) < MIN_VEIN_SEPARATION_SQ) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean hasSeededChunk(int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        for (int i = 0; i < seededCount; i++) {
            if (seededChunks[i] == key) return true;
        }
        return false;
    }

    public synchronized void markChunkSeeded(int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        for (int i = 0; i < seededCount; i++) {
            if (seededChunks[i] == key) return;
        }
        seededChunks[seededCursor] = key;
        seededCursor = (seededCursor + 1) % MAX_SEEDED_CHUNKS;
        if (seededCount < MAX_SEEDED_CHUNKS) seededCount++;
    }

    /**
     * Record a real ore mined by the player so future bait veins adapt to what
     * they are actually hunting (iron, gold, diamond, debris, redstone, lapis, etc.).
     */
    public synchronized void recordMinedOre(String oreFamily, long nowMs) {
        if (oreFamily == null || oreFamily.isEmpty()) return;
        if (oreWindowStartMs == 0L || (nowMs - oreWindowStartMs) > ORE_PREF_WINDOW_MS) {
            recentOreCounts.clear();
            oreWindowStartMs = nowMs;
        }
        recentOreCounts.merge(oreFamily, 1, Integer::sum);
    }

    /**
     * Pick a natural ore family matching dimension, Y-level, and (weighted 70%)
     * whatever ore the player has recently been mining.
     */
    public synchronized String pickOreFamily(boolean isNether, int targetY, long seed, long nowMs) {
        if (oreWindowStartMs > 0L && (nowMs - oreWindowStartMs) > ORE_PREF_WINDOW_MS) {
            recentOreCounts.clear();
            oreWindowStartMs = nowMs;
        }

        List<String> valid = new ArrayList<>(8);
        List<Integer> naturalWeights = new ArrayList<>(8);

        if (isNether) {
            if (targetY <= 24) {
                add(valid, naturalWeights, "ancient_debris", 55);
                add(valid, naturalWeights, "nether_gold", 25);
                add(valid, naturalWeights, "nether_quartz", 20);
            } else {
                add(valid, naturalWeights, "nether_quartz", 45);
                add(valid, naturalWeights, "nether_gold", 40);
                add(valid, naturalWeights, "ancient_debris", 15);
            }
        } else {
            if (targetY < 0) {
                add(valid, naturalWeights, "diamond", targetY <= -32 ? 36 : 24);
                add(valid, naturalWeights, "gold", 20);
                add(valid, naturalWeights, "iron", 18);
                add(valid, naturalWeights, "redstone", 16);
                if (targetY >= -32) {
                    add(valid, naturalWeights, "lapis", 10);
                }
            } else if (targetY <= 16) {
                add(valid, naturalWeights, "iron", 30);
                add(valid, naturalWeights, "gold", 20);
                add(valid, naturalWeights, "diamond", 20);
                add(valid, naturalWeights, "redstone", 15);
                add(valid, naturalWeights, "lapis", 15);
            } else if (targetY <= 32) {
                add(valid, naturalWeights, "iron", 35);
                add(valid, naturalWeights, "gold", 20);
                add(valid, naturalWeights, "copper", 25);
                add(valid, naturalWeights, "lapis", 12);
                add(valid, naturalWeights, "coal", 8);
            } else {
                add(valid, naturalWeights, "iron", 40);
                add(valid, naturalWeights, "copper", 30);
                add(valid, naturalWeights, "coal", 20);
                add(valid, naturalWeights, "emerald", 10);
            }
        }

        // Mix RNG deterministically from seed
        long h = mix64(seed);
        boolean usePlayerPref = (Math.floorMod(h, 100L) < 70L) && !recentOreCounts.isEmpty();
        if (usePlayerPref) {
            int totalPref = 0;
            for (String f : valid) {
                totalPref += recentOreCounts.getOrDefault(f, 0);
            }
            if (totalPref > 0) {
                int roll = (int) Math.floorMod(mix64(seed ^ 0x9E3779B97F4A7C15L), totalPref);
                int acc = 0;
                for (String f : valid) {
                    int c = recentOreCounts.getOrDefault(f, 0);
                    if (c <= 0) continue;
                    acc += c;
                    if (roll < acc) return f;
                }
            }
        }

        int totalW = 0;
        for (int w : naturalWeights) totalW += w;
        int roll = (int) Math.floorMod(mix64(seed ^ 0xBF58476D1CE4E5B9L), totalW);
        int acc = 0;
        for (int i = 0; i < valid.size(); i++) {
            acc += naturalWeights.get(i);
            if (roll < acc) return valid.get(i);
        }
        return valid.get(0);
    }

    /**
     * Natural vanilla-like vein cluster size for the given ore family.
     */
    public static int targetVeinSize(String oreFamily, long seed) {
        long r = Math.abs(mix64(seed ^ 0x94D049BB133111EBL));
        return switch (oreFamily) {
            case "emerald" -> 1 + (int) (r % 2);        // 1-2
            case "ancient_debris" -> 1 + (int) (r % 3); // 1-3
            case "diamond" -> 2 + (int) (r % 4);        // 2-5
            case "gold", "lapis" -> 3 + (int) (r % 4);  // 3-6
            case "redstone", "nether_gold" -> 4 + (int) (r % 4); // 4-7
            default -> 4 + (int) (r % 5);               // 4-8 (iron, copper, coal, quartz)
        };
    }

    /**
     * Minimum natural vein block count required before injecting a fake vein so X-Rayers
     * cannot easily dismiss unrealistic single-block diamond/iron/gold veins.
     */
    public static int minVeinSize(String oreFamily) {
        return switch (oreFamily) {
            case "emerald", "ancient_debris" -> 1;
            case "diamond", "gold", "lapis", "redstone", "nether_gold" -> 2;
            default -> 3;
        };
    }

    public synchronized void recordPlaced(int x, int y, int z, String oreName, long nowMs) {
        recordPlacedVein(List.of(new int[]{x, y, z}), oreName, nowMs, false, 0.0, 0.0, 0.0, 0.0);
    }

    public synchronized void recordPlaced(
        int x, int y, int z, String oreName, long nowMs,
        double originX, double originZ, double fwdX, double fwdZ
    ) {
        recordPlacedVein(List.of(new int[]{x, y, z}), oreName, nowMs, true, originX, originZ, fwdX, fwdZ);
    }

    public synchronized void recordPlacedVein(
        List<int[]> blocks, String oreName, long nowMs,
        boolean hasTunnelRef, double originX, double originZ, double fwdX, double fwdZ
    ) {
        if (blocks == null || blocks.isEmpty()) return;
        // Avoid duplicating an overlapping vein
        for (int[] c : blocks) {
            for (BaitVein existing : active) {
                for (int[] ec : existing.blocks) {
                    if (ec[0] == c[0] && ec[1] == c[1] && ec[2] == c[2]) return;
                }
            }
        }
        if (active.size() >= MAX_ACTIVE_VEINS_PER_PLAYER) {
            active.remove(0);
        }
        List<int[]> copy = new ArrayList<>(blocks.size());
        for (int[] c : blocks) {
            copy.add(new int[]{c[0], c[1], c[2]});
        }
        active.add(new BaitVein(copy, oreName, nowMs, hasTunnelRef, originX, originZ, fwdX, fwdZ));
        lastPlaceMs = nowMs;
    }

    /**
     * Check whether a started block break either DIRECTLY hits a fake bait vein (X-Ray catch!)
     * or exposes one by breaking an adjacent block:
     * - One vein counts as AT MOST one hit toward bans (mining all blocks of a vein restores
     *   them cleanly without double-counting).
     * - Off-axis approach toward a buried vein keeps it armed until directly hit.
     * - Straight-line lucky strip-miner grazing an edge restores the whole vein silently.
     */
    public synchronized MineReaction onStartBreak(int bx, int by, int bz) {
        if (active.isEmpty()) return MineReaction.NONE;

        List<int[]> toRestore = null;
        String alert = null;

        Iterator<BaitVein> it = active.iterator();
        while (it.hasNext()) {
            BaitVein v = it.next();
            int minManhattan = Integer.MAX_VALUE;
            for (int[] c : v.blocks) {
                int m = Math.abs(bx - c[0]) + Math.abs(by - c[1]) + Math.abs(bz - c[2]);
                if (m < minManhattan) minManhattan = m;
                if (minManhattan == 0) break;
            }
            if (minManhattan == 0) {
                it.remove();
                if (toRestore == null) toRestore = new ArrayList<>(v.blocks.size());
                for (int[] c : v.blocks) {
                    toRestore.add(new int[]{c[0], c[1], c[2]});
                }
                if (!v.hitRecorded) {
                    v.hitRecorded = true;
                    totalHits++;
                    String conf = totalHits >= 2 ? "CONFIRMED" : "SUSPECT";
                    alert = String.format(
                        Locale.ROOT,
                        "HONEYPOT:XRAY (%s, hit fake %s vein [%db] at %d,%d,%d, hits=%d)",
                        conf, v.oreName, v.blocks.size(), v.anchorX, v.anchorY, v.anchorZ, totalHits
                    );
                }
            } else if (minManhattan == 1) {
                if (v.isOffAxisApproach(bx, bz)) {
                    continue;
                }
                it.remove();
                if (toRestore == null) toRestore = new ArrayList<>(v.blocks.size());
                for (int[] c : v.blocks) {
                    toRestore.add(new int[]{c[0], c[1], c[2]});
                }
            }
        }

        if (alert == null && toRestore == null) return MineReaction.NONE;
        return new MineReaction(alert, toRestore != null ? toRestore : List.of());
    }

    /**
     * Unconditionally clears and returns any bait vein touching (Manhattan <= 1) a block broken
     * by another player, preventing desynced/floating fake ores from being exposed.
     */
    public synchronized List<int[]> onNeighborExposed(int bx, int by, int bz) {
        if (active.isEmpty()) return List.of();
        List<int[]> toRestore = null;
        Iterator<BaitVein> it = active.iterator();
        while (it.hasNext()) {
            BaitVein v = it.next();
            boolean exposed = false;
            for (int[] c : v.blocks) {
                int m = Math.abs(bx - c[0]) + Math.abs(by - c[1]) + Math.abs(bz - c[2]);
                if (m <= 1) {
                    exposed = true;
                    break;
                }
            }
            if (exposed) {
                it.remove();
                if (toRestore == null) toRestore = new ArrayList<>(v.blocks.size());
                for (int[] c : v.blocks) {
                    toRestore.add(new int[]{c[0], c[1], c[2]});
                }
            }
        }
        return toRestore != null ? toRestore : List.of();
    }

    /**
     * Clears and returns every bait block belonging to any vein within {@code radius + 4.0}
     * blocks of an explosion center (TNT, beds, respawn anchors, creepers, crystals, etc.)
     * so legitimate players never see or mine exposed fake ores in blast craters.
     */
    public synchronized List<int[]> onExplosion(double cx, double cy, double cz, float radius) {
        if (active.isEmpty()) return List.of();
        double clearR = Math.max(0.0, Float.isFinite(radius) ? radius : 4.0) + 4.0;
        double clearRSq = clearR * clearR;

        List<int[]> toRestore = null;
        Iterator<BaitVein> it = active.iterator();
        while (it.hasNext()) {
            BaitVein v = it.next();
            boolean hit = false;
            for (int[] c : v.blocks) {
                if (distSq(c[0] + 0.5, c[1] + 0.5, c[2] + 0.5, cx, cy, cz) <= clearRSq) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                it.remove();
                if (toRestore == null) toRestore = new ArrayList<>(v.blocks.size());
                for (int[] c : v.blocks) {
                    toRestore.add(new int[]{c[0], c[1], c[2]});
                }
            }
        }
        return toRestore != null ? toRestore : List.of();
    }

    public synchronized List<int[]> drainAll() {
        if (active.isEmpty()) return List.of();
        List<int[]> out = new ArrayList<>();
        for (BaitVein v : active) {
            for (int[] c : v.blocks) {
                out.add(new int[]{c[0], c[1], c[2]});
            }
        }
        active.clear();
        return out;
    }

    public synchronized int activeCount() {
        return active.size();
    }

    public synchronized int activeBlockCount() {
        int sum = 0;
        for (BaitVein v : active) sum += v.blocks.size();
        return sum;
    }

    public synchronized int getTotalHits() {
        return totalHits;
    }

    private static void add(List<String> names, List<Integer> weights, String name, int w) {
        names.add(name);
        weights.add(w);
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return dx * dx + dy * dy + dz * dz;
    }
}
