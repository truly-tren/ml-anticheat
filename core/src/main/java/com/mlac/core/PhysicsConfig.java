package com.mlac.core;

/**
 * Configuration for the deterministic physics & safety check layer that runs alongside
 * the ML behavioral model (catches NoFall, Fly/Hover, blatant Speed, Reach, Timer, FastBreak).
 */
public final class PhysicsConfig {
    public boolean enabled = true;

    // NoFall: verify client onGround claim against server block collision below AABB
    public boolean nofallEnabled = true;
    public boolean nofallEnforceDamage = true;

    // Fly / Hover / Ascend detection + optional safe-ground setback
    public boolean flyEnabled = true;
    public boolean enableSetback = true;
    // Cancel/block violating attacks, breaks, timer bursts, ElytraFly, and NoSlow when detected
    public boolean cancelViolations = true;
    public int flyHoverMinAirTicks = 14;
    public int flyHoverStreak = 8;
    public int flyAscendStreak = 3;

    // Blatant airborne horizontal speed (ice/soul-speed-safe)
    public boolean speedEnabled = true;
    public int speedStreak = 6;

    // Packet timer rate check (nominal = 20 pkt/s)
    public boolean timerEnabled = true;
    public float maxMovePacketsPerSec = 25.0f;

    // Combat reach (eye-to-AABB minimum distance; vanilla survival = 3.0)
    public boolean reachEnabled = true;
    public float maxReach = 4.1f;
    public float maxReachHighPing = 4.5f;

    // Combat Hitboxes check (crosshair ray-to-AABB miss distance)
    public boolean hitboxEnabled = true;
    public float hitboxMaxMiss = 0.55f;
    public int hitboxStreak = 3;

    // NoSlow check (sustained high ground speed while eating/drinking/blocking/drawing bow)
    public boolean noSlowEnabled = true;
    public int noSlowMinUseTicks = 6;
    public int noSlowStreak = 8;

    // Blatant Velocity / Anti-KB check (verifies server-sent knockback/impulse displacement)
    public boolean velocityEnabled = true;
    public double velocityMinExpectedH = 0.25;
    public double velocityMinExpectedY = 0.22;
    public double velocityMaxRatio = 0.20;
    public int velocityStreak = 3;

    // FastBreak instant check (non-instamine solid blocks only)
    public boolean fastBreakEnabled = true;
    public float minBreakRatio = 0.50f;
    public float minExpectedBreakTicks = 6.0f;
    public int fastBreakStreak = 2;

    // Per-check alert cooldown (ms)
    public long alertCooldownMs = 2000L;
    public float maxMsptGrace = 70.0f;
}
