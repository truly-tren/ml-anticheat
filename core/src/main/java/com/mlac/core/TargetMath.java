package com.mlac.core;

/**
 * Pure math helper for computing angle delta between a player's look vector
 * and the direction vector toward a target point (shared by Paper and Fabric).
 */
public final class TargetMath {
    private TargetMath() {}

    public static float angleDeltaDegrees(
        double eyeX, double eyeY, double eyeZ,
        float yawDeg, float pitchDeg,
        double targetX, double targetY, double targetZ
    ) {
        double dx = targetX - eyeX;
        double dy = targetY - eyeY;
        double dz = targetZ - eyeZ;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-5) {
            return 0f;
        }
        double tx = dx / len;
        double ty = dy / len;
        double tz = dz / len;

        // Minecraft look vector convention
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        double lx = -Math.sin(yawRad) * cosPitch;
        double ly = -Math.sin(pitchRad);
        double lz = Math.cos(yawRad) * cosPitch;

        double dot = lx * tx + ly * ty + lz * tz;
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return (float) Math.toDegrees(Math.acos(dot));
    }

    public static float distance(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * Exact minimum Euclidean distance from point (px, py, pz) to axis-aligned bounding box.
     */
    public static float distanceToBox(
        double px, double py, double pz,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        double cx = Math.max(minX, Math.min(px, maxX));
        double cy = Math.max(minY, Math.min(py, maxY));
        double cz = Math.max(minZ, Math.min(pz, maxZ));
        return distance(px, py, pz, cx, cy, cz);
    }

    /**
     * Returns true if the ray segment (origin + t * dir, t in [0, maxDist]) intersects the given AABB.
     */
    public static boolean rayIntersectsBox(
        double ox, double oy, double oz,
        double dx, double dy, double dz,
        double maxDist,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        double tMin = 0.0;
        double tMax = maxDist;

        // X slab
        if (Math.abs(dx) < 1e-8) {
            if (ox < minX || ox > maxX) return false;
        } else {
            double inv = 1.0 / dx;
            double t1 = (minX - ox) * inv;
            double t2 = (maxX - ox) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return false;
        }
        // Y slab
        if (Math.abs(dy) < 1e-8) {
            if (oy < minY || oy > maxY) return false;
        } else {
            double inv = 1.0 / dy;
            double t1 = (minY - oy) * inv;
            double t2 = (maxY - oy) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return false;
        }
        // Z slab
        if (Math.abs(dz) < 1e-8) {
            if (oz < minZ || oz > maxZ) return false;
        } else {
            double inv = 1.0 / dz;
            double t1 = (minZ - oz) * inv;
            double t2 = (maxZ - oz) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return false;
        }
        return true;
    }

    /**
     * Computes the minimum Euclidean distance from the player's look ray segment
     * (eye + t * lookDir, t in [0, maxDist]) to the given axis-aligned bounding box.
     * Returns 0.0f if the ray intersects the box.
     */
    public static float rayDistanceToBox(
        double eyeX, double eyeY, double eyeZ,
        float yawDeg, float pitchDeg,
        double maxDist,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        double dx = -Math.sin(yawRad) * cosPitch;
        double dy = -Math.sin(pitchRad);
        double dz = Math.cos(yawRad) * cosPitch;

        if (rayIntersectsBox(eyeX, eyeY, eyeZ, dx, dy, dz, maxDist, minX, minY, minZ, maxX, maxY, maxZ)) {
            return 0f;
        }

        // Dense coarse-to-fine search along the ray segment (zero allocations, sub-millimeter accuracy)
        double bestDistSq = Double.MAX_VALUE;
        int steps = 24;
        double step = maxDist / steps;
        double bestT = 0.0;
        for (int i = 0; i <= steps; i++) {
            double t = i * step;
            double px = eyeX + dx * t;
            double py = eyeY + dy * t;
            double pz = eyeZ + dz * t;
            double cx = Math.max(minX, Math.min(px, maxX));
            double cy = Math.max(minY, Math.min(py, maxY));
            double cz = Math.max(minZ, Math.min(pz, maxZ));
            double ex = px - cx, ey = py - cy, ez = pz - cz;
            double dSq = ex * ex + ey * ey + ez * ez;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestT = t;
            }
        }
        // Refine around bestT with golden-section-like shrinking steps
        double span = step;
        for (int iter = 0; iter < 10; iter++) {
            double lo = Math.max(0.0, bestT - span);
            double hi = Math.min(maxDist, bestT + span);
            double mid1 = lo + (hi - lo) / 3.0;
            double mid2 = hi - (hi - lo) / 3.0;
            double d1 = pointToBoxDistSq(eyeX + dx * mid1, eyeY + dy * mid1, eyeZ + dz * mid1, minX, minY, minZ, maxX, maxY, maxZ);
            double d2 = pointToBoxDistSq(eyeX + dx * mid2, eyeY + dy * mid2, eyeZ + dz * mid2, minX, minY, minZ, maxX, maxY, maxZ);
            if (d1 < d2) {
                if (d1 < bestDistSq) { bestDistSq = d1; bestT = mid1; }
                span = (hi - lo) * 0.5;
            } else {
                if (d2 < bestDistSq) { bestDistSq = d2; bestT = mid2; }
                span = (hi - lo) * 0.5;
            }
        }
        return (float) Math.sqrt(bestDistSq);
    }

    private static double pointToBoxDistSq(
        double px, double py, double pz,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        double cx = Math.max(minX, Math.min(px, maxX));
        double cy = Math.max(minY, Math.min(py, maxY));
        double cz = Math.max(minZ, Math.min(pz, maxZ));
        double ex = px - cx, ey = py - cy, ez = pz - cz;
        return ex * ex + ey * ey + ez * ez;
    }

    public static float speedModifier(int speedAmp, int slowAmp, boolean sprinting, boolean dolphinsGrace) {
        float mod = 1.0f;
        if (speedAmp >= 0) mod += 0.2f * (speedAmp + 1);
        if (slowAmp >= 0) mod -= 0.15f * (slowAmp + 1);
        if (sprinting) mod += 0.3f;
        if (dolphinsGrace) mod += 0.5f;
        return FeatureSchema.clamp(mod, 0.1f, 4.0f);
    }
}
