package com.mlac.core;

/**
 * Shared feature schema identical across core, paper, fabric, and trainer.
 * Tensor shape fed to the model: [batch, WINDOW_SIZE (64), NUM_FEATURES (41)].
 */
public final class FeatureSchema {
    public static final int WINDOW_SIZE = 64;
    public static final int NUM_FEATURES = 41;
    public static final int WINDOW_FLOATS = WINDOW_SIZE * NUM_FEATURES;
    public static final int DEFAULT_STRIDE = 16;

    // Movement (0..12)
    public static final int F_DELTA_X = 0;
    public static final int F_DELTA_Y = 1;
    public static final int F_DELTA_Z = 2;
    public static final int F_HORIZ_SPEED = 3;
    public static final int F_VERT_ACCEL = 4;
    public static final int F_ON_GROUND = 5;
    public static final int F_IN_LIQUID = 6;
    public static final int F_ON_CLIMBABLE = 7;
    public static final int F_IS_GLIDING = 8;
    public static final int F_IS_VEHICLE = 9;
    public static final int F_SPEED_MOD = 10;
    public static final int F_JUMP_MOD = 11;
    public static final int F_MOVEMENT_FLAGS = 12;

    // Combat & Camera (13..23)
    public static final int F_DELTA_YAW = 13;
    public static final int F_DELTA_PITCH = 14;
    public static final int F_ANG_VEL = 15;
    public static final int F_ANG_ACCEL = 16;
    public static final int F_ANG_JERK = 17;
    public static final int F_GCD_ERR_YAW = 18;
    public static final int F_GCD_ERR_PITCH = 19;
    public static final int F_ATTACK_FLAG = 20;
    public static final int F_ATTACK_INTERVAL = 21;
    public static final int F_TARGET_DIST = 22;
    public static final int F_TARGET_ANGLE_DELTA = 23;

    // Mining, World Interaction & Network Context (24..33)
    public static final int F_BREAK_DURATION_RATIO = 24;
    public static final int F_BREAK_COMPLETED = 25;
    public static final int F_BREAK_CADENCE_TICKS = 26;
    public static final int F_PLACE_ANGLE_SNAP = 27;
    public static final int F_PLACE_FLAG = 28;
    public static final int F_SLOT_SWITCH_COUNT = 29;
    public static final int F_PING_MS = 30;
    public static final int F_SERVER_MSPT = 31;
    public static final int F_PACKET_INTERVAL_MS = 32;
    public static final int F_PACKETS_PER_TICK = 33;

    // Special vanilla state & knockback context (34..37)
    public static final int F_HAS_LEVITATION = 34;
    public static final int F_HAS_SLOW_FALLING = 35;
    public static final int F_IN_SPECIAL_BLOCK = 36;
    public static final int F_HURT_ACTIVE = 37;

    // Item-use & expected knockback context (38..40) for NoSlow & Anti-KB visibility
    public static final int F_IS_USING_ITEM = 38;
    public static final int F_USE_SPEED_MULT = 39;
    public static final int F_EXPECTED_VEL_MAG = 40;

    public static final String[] NAMES = {
        "deltaX", "deltaY", "deltaZ", "horizSpeed", "vertAccel",
        "onGround", "inLiquid", "onClimbable", "isGliding", "isVehicle",
        "speedMod", "jumpMod", "movementFlags",
        "deltaYaw", "deltaPitch", "angVel", "angAccel", "angJerk",
        "gcdErrorYaw", "gcdErrorPitch", "attackFlag", "attackIntervalTicks",
        "targetDistance", "targetAngleDelta",
        "breakDurationRatio", "breakCompleted", "breakCadenceTicks",
        "placeAngleSnap", "placeFlag", "slotSwitchCount",
        "pingMs", "serverMspt", "packetIntervalMs", "packetsPerTick",
        "hasLevitation", "hasSlowFalling", "inSpecialBlock", "hurtActive",
        "isUsingItem", "useSpeedMult", "expectedVelMag"
    };

    private FeatureSchema() {}

    public static float clamp(float value, float min, float max) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return 0.0f;
        }
        return Math.max(min, Math.min(max, value));
    }

    public static float wrapDegrees(float degrees) {
        float d = degrees % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return d;
    }
}
