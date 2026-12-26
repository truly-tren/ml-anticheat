package com.mlac.core;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared distance-gated Anti-ESP visibility state tracker.
 *
 * Design:
 * - Players closer than minDistance (default 16 blocks) are ALWAYS visible (zero peek pop-in).
 * - Becoming visible unhides immediately; hiding requires 2 consecutive occluded checks
 *   so players walking past thin pillars/trees never flicker.
 * - Uses viewer-to-target UUID pairs with zero allocation on cache hits.
 */
public final class AntiEspState {
    public boolean enabled = true;
    public double minDistance = 16.0;
    public double maxCheckDistance = 96.0;
    public int checkIntervalTicks = 5;
    public int hideConfirmStreak = 2;
    // Hard per-update raycast budget so even 200+ clustered players cannot spike main-thread MSPT
    public int maxRaycastsPerUpdate = 192;

    public static long cellKey(double x, double z, double cellSize) {
        int cx = (int) Math.floor(x / cellSize);
        int cz = (int) Math.floor(z / cellSize);
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    // viewer -> set of currently hidden target UUIDs
    private final ConcurrentHashMap<UUID, Set<UUID>> hidden = new ConcurrentHashMap<>();
    // viewer -> (target -> consecutive occluded check count)
    private final ConcurrentHashMap<UUID, Map<UUID, Integer>> streaks = new ConcurrentHashMap<>();

    public enum Transition {
        NO_CHANGE,
        HIDE,
        SHOW
    }

    public boolean isHidden(UUID viewer, UUID target) {
        Set<UUID> set = hidden.get(viewer);
        return set != null && set.contains(target);
    }

    /**
     * Update visibility decision for one (viewer, target) pair.
     */
    public Transition update(UUID viewer, UUID target, double distSq, boolean occluded) {
        double minSq = minDistance * minDistance;
        if (!enabled || distSq <= minSq || !occluded) {
            Map<UUID, Integer> stMap = streaks.get(viewer);
            if (stMap != null) stMap.remove(target);
            Set<UUID> set = hidden.get(viewer);
            if (set != null && set.remove(target)) {
                return Transition.SHOW;
            }
            return Transition.NO_CHANGE;
        }

        // Occluded and beyond minDistance: require confirmation streak before hiding
        Map<UUID, Integer> stMap = streaks.computeIfAbsent(viewer, k -> new ConcurrentHashMap<>());
        int s = stMap.merge(target, 1, Integer::sum);
        if (s >= hideConfirmStreak) {
            Set<UUID> set = hidden.computeIfAbsent(viewer, k -> ConcurrentHashMap.newKeySet());
            if (set.add(target)) {
                return Transition.HIDE;
            }
        }
        return Transition.NO_CHANGE;
    }

    public void removePlayer(UUID id) {
        hidden.remove(id);
        streaks.remove(id);
        for (Set<UUID> set : hidden.values()) set.remove(id);
        for (Map<UUID, Integer> map : streaks.values()) map.remove(id);
    }

    public int totalHiddenPairs() {
        int sum = 0;
        for (Set<UUID> set : hidden.values()) sum += set.size();
        return sum;
    }

    public void clear() {
        hidden.clear();
        streaks.clear();
    }
}
