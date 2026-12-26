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

    public static float speedModifier(int speedAmp, int slowAmp, boolean sprinting, boolean dolphinsGrace) {
        float mod = 1.0f;
        if (speedAmp >= 0) mod += 0.2f * (speedAmp + 1);
        if (slowAmp >= 0) mod -= 0.15f * (slowAmp + 1);
        if (sprinting) mod += 0.3f;
        if (dolphinsGrace) mod += 0.5f;
        return FeatureSchema.clamp(mod, 0.1f, 4.0f);
    }
}
