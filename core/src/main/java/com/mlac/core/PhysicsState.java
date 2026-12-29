package com.mlac.core;

/**
 * Zero-allocation per-player deterministic physics state (NoFall, Fly/Hover, Speed,
 * Timer, Reach, FastBreak). Runs on the main server thread in O(1) per tick.
 */
public final class PhysicsState {
    private boolean hasSafePos = false;
    private double safeX, safeY, safeZ;

    private boolean initialized = false;
    private double lastX, lastY, lastZ;

    // Grace timers (join, teleport, respawn, knockback, elytra landing, water exit)
    private int graceTicks = 0;
    private volatile int knockbackGraceTicks = 0;
    private volatile int launchGraceCapTicks = 0;
    private volatile boolean leftGroundAfterLaunch = false;
    private int exemptTailTicks = 0;
    private volatile double lastDy = 0.0;
    private volatile double lastHorizSpeed = 0.0;
    private double prevDy = 0.0;
    private boolean prevHurtActive = false;

    // NoFall state
    private double trackedFallDist = 0.0;
    private int noFallSpoofTicks = 0;
    private long lastNoFallAlertMs = -1_000_000L;

    // Fly / Hover / Ascend / ElytraFly state
    private int airTicks = 0;
    private int hoverStreak = 0;
    private int ascendStreak = 0;
    private int elytraHoverStreak = 0;
    private int elytraClimbStreak = 0;
    private int elytraEnergyTicks = 0;
    private double elytraEnergyDySum = 0.0;
    private int elytraEnergyUpTicks = 0;
    private volatile int elytraFireworkGraceTicks = 0;
    private long lastFlyAlertMs = -1_000_000L;

    // Blatant airborne speed state
    private int speedStreak = 0;
    private long lastSpeedAlertMs = -1_000_000L;

    // Packet timer window (last 40 move packet timestamps in ms; guarded by timerLock for Netty/main-thread safety)
    private final Object timerLock = new Object();
    private final long[] pktTimesMs = new long[40];
    private int pktHead = 0;
    private int pktCount = 0;
    private int timerStreak = 0;
    private long lastTimerAlertMs = -1_000_000L;

    // Reach, Hitboxes, NoSlow & FastBreak
    private long lastReachAlertMs = -1_000_000L;
    private boolean lastReachViolated = false;
    private int hitboxStreak = 0;
    private long lastHitboxFlagMs = -1_000_000L;
    private long lastHitboxAlertMs = -1_000_000L;
    private long hitboxBlockUntilMs = 0L;
    private boolean lastHitboxViolated = false;
    private int noSlowStreak = 0;
    private long lastNoSlowAlertMs = -1_000_000L;
    private boolean lastNoSlowViolated = false;
    private int fastBreakStreak = 0;
    private long lastBreakAlertMs = -1_000_000L;
    private long fastBreakBlockUntilMs = 0L;
    private boolean lastFastBreakViolated = false;
    private boolean lastElytraViolated = false;
    private int pendingCancelAttackEntityId = -1;
    private long pendingCancelAttackUntilMs = 0L;
    private boolean hasPendingCancelBreak = false;
    private int pendingCancelBreakX, pendingCancelBreakY, pendingCancelBreakZ;
    private long pendingCancelBreakUntilMs = 0L;

    // Blatant Velocity / Anti-KB state (single pending KB window; never overwritten during spam hits)
    private boolean pendingVel = false;
    private double velExpX = 0.0, velExpZ = 0.0;
    private double velExpH = 0.0, velExpY = 0.0;
    private double velDirX = 0.0, velDirZ = 0.0;
    private double velStartX = 0.0, velStartY = 0.0, velStartZ = 0.0;
    private double velBestProjH = 0.0, velBestDy = 0.0;
    private double velInitialDy = 0.0;
    private int velRemainingTicks = 0;
    private int velocityStreak = 0;
    private long lastVelocityFlagMs = -1_000_000L;
    private long lastVelocityAlertMs = -1_000_000L;
    private long velocityBlockUntilMs = 0L;
    private boolean lastVelocityViolated = false;
    private double lastVelReapplyX = 0.0, lastVelReapplyY = 0.0, lastVelReapplyZ = 0.0;
    private long skipVelRecordUntilMs = 0L;
    private static final int SKIP_RING_SIZE = 4;
    private final double[] skipVecX = new double[SKIP_RING_SIZE];
    private final double[] skipVecY = new double[SKIP_RING_SIZE];
    private final double[] skipVecZ = new double[SKIP_RING_SIZE];
    private final long[] skipVecUntilMs = new long[SKIP_RING_SIZE];
    private int skipVecCursor = 0;
    private int teleportAllowance = 0;

    private static final long NANO_ORIGIN = System.nanoTime();

    public static long monotonicMs() {
        return (System.nanoTime() - NANO_ORIGIN) / 1_000_000L;
    }

    public static long monotonicMs(long nowNs) {
        return (nowNs - NANO_ORIGIN) / 1_000_000L;
    }

    public static long monotonicMsFromStart() {
        return Math.max(0L, (System.nanoTime() - NANO_ORIGIN) / 1_000_000L);
    }

    public void reset(double x, double y, double z, int grace) {
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
        this.safeX = x;
        this.safeY = y;
        this.safeZ = z;
        this.hasSafePos = true;
        this.initialized = true;
        this.graceTicks = Math.max(this.graceTicks, grace);
        this.knockbackGraceTicks = 0;
        this.launchGraceCapTicks = 0;
        this.leftGroundAfterLaunch = false;
        this.lastDy = 0.0;
        this.lastHorizSpeed = 0.0;
        this.prevDy = 0.0;
        this.prevHurtActive = false;
        this.trackedFallDist = 0.0;
        this.noFallSpoofTicks = 0;
        this.airTicks = 0;
        this.hoverStreak = 0;
        this.ascendStreak = 0;
        this.elytraHoverStreak = 0;
        this.elytraClimbStreak = 0;
        this.elytraEnergyTicks = 0;
        this.elytraEnergyDySum = 0.0;
        this.elytraEnergyUpTicks = 0;
        this.elytraFireworkGraceTicks = 0;
        this.lastElytraViolated = false;
        this.speedStreak = 0;
        synchronized (timerLock) {
            this.pktHead = 0;
            this.pktCount = 0;
        }
        this.timerStreak = 0;
        this.lastReachViolated = false;
        this.hitboxStreak = 0;
        this.hitboxBlockUntilMs = 0L;
        this.lastHitboxViolated = false;
        this.noSlowStreak = 0;
        this.lastNoSlowViolated = false;
        this.fastBreakStreak = 0;
        this.fastBreakBlockUntilMs = 0L;
        this.lastFastBreakViolated = false;
        this.pendingCancelAttackEntityId = -1;
        this.hasPendingCancelBreak = false;
        this.teleportAllowance = 2;
        synchronized (this) {
            this.pendingVel = false;
            this.velocityStreak = 0;
            this.velocityBlockUntilMs = 0L;
            this.lastVelocityViolated = false;
            this.lastVelReapplyX = 0.0;
            this.lastVelReapplyY = 0.0;
            this.lastVelReapplyZ = 0.0;
            this.skipVelRecordUntilMs = 0L;
            for (int i = 0; i < SKIP_RING_SIZE; i++) {
                this.skipVecUntilMs[i] = 0L;
            }
        }
    }

    public void grantGrace(int ticks) {
        this.graceTicks = Math.max(this.graceTicks, ticks);
    }

    /**
     * Grant temporary Fly/Speed/NoFall grace after server-applied velocity
     * (Wind Charges, End Crystals, TNT, Respawn Anchors, Mace/Knockback, Pistons).
     */
    public void grantVelocityGrace(int ticks) {
        this.knockbackGraceTicks = Math.max(this.knockbackGraceTicks, ticks);
        this.hoverStreak = 0;
        this.ascendStreak = 0;
        this.elytraHoverStreak = 0;
        this.elytraClimbStreak = 0;
        this.speedStreak = 0;
        this.noFallSpoofTicks = 0;
        this.noSlowStreak = 0;
    }

    /**
     * Records a server-verified firework rocket boost during Elytra flight so legitimate
     * firework climbs/cruises never trigger the deterministic ElytraFly check.
     */
    public void grantFireworkBoost(int ticks) {
        this.elytraFireworkGraceTicks = Math.max(this.elytraFireworkGraceTicks, ticks);
        this.elytraHoverStreak = 0;
        this.elytraClimbStreak = 0;
        this.elytraEnergyTicks = 0;
        this.elytraEnergyDySum = 0.0;
        this.elytraEnergyUpTicks = 0;
    }

    /**
     * Deterministic ElytraFly check (catches Control/Vanilla/Creative-style Elytra hover,
     * bobbing hover, and zero-acceleration constant climbs that bypass hardExempt).
     * Never fires during firework rocket boosts, Riptide spin attacks, water, vehicles, or lag.
     */
    public String checkElytraFly(
        PhysicsConfig cfg,
        boolean isFallFlying,
        boolean isAutoSpinAttack,
        boolean serverGround,
        boolean inLiquid,
        boolean isVehicle,
        boolean allowFlight,
        boolean hasLevitation,
        boolean hasSlowFalling,
        float serverMspt,
        long nowMs
    ) {
        if (elytraFireworkGraceTicks > 0) {
            elytraFireworkGraceTicks--;
        }
        lastElytraViolated = false;
        if (!cfg.enabled || !cfg.flyEnabled || !isFallFlying || isAutoSpinAttack
            || serverGround || inLiquid || isVehicle || allowFlight || hasLevitation || hasSlowFalling
            || graceTicks > 0 || knockbackGraceTicks > 0 || serverMspt > cfg.maxMsptGrace) {
            elytraHoverStreak = 0;
            elytraClimbStreak = 0;
            elytraEnergyTicks = 0;
            elytraEnergyDySum = 0.0;
            elytraEnergyUpTicks = 0;
            return null;
        }
        if (elytraFireworkGraceTicks > 0) {
            elytraHoverStreak = 0;
            elytraClimbStreak = 0;
            elytraEnergyTicks = 0;
            elytraEnergyDySum = 0.0;
            elytraEnergyUpTicks = 0;
            return null;
        }
        // Vanilla Elytra gravity changes dy every single tick; sustained |dy| < 0.015 is impossible without hover hacks.
        if (Math.abs(lastDy) < 0.015) {
            elytraHoverStreak++;
            elytraClimbStreak = Math.max(0, elytraClimbStreak - 1);
        } else if (lastDy > 0.08 && Math.abs(lastDy - prevDy) < 0.004) {
            // Constant zero-acceleration upward climb without firework boost
            elytraClimbStreak++;
            elytraHoverStreak = Math.max(0, elytraHoverStreak - 1);
        } else {
            elytraHoverStreak = Math.max(0, elytraHoverStreak - 2);
            elytraClimbStreak = Math.max(0, elytraClimbStreak - 2);
        }

        // Bobbing-resistant energy window: catches +/-0.02 sinusoidal hovering/climbing without fireworks
        if (Math.abs(lastDy) <= 0.08 && lastDy >= -0.06) {
            elytraEnergyTicks++;
            elytraEnergyDySum += lastDy;
            if (lastDy >= -0.005) {
                elytraEnergyUpTicks++;
            }
        } else if (lastDy < -0.10) {
            elytraEnergyTicks = Math.max(0, elytraEnergyTicks - 3);
            elytraEnergyDySum = Math.min(0.0, elytraEnergyDySum * 0.5);
            elytraEnergyUpTicks = Math.max(0, elytraEnergyUpTicks - 3);
        } else {
            elytraEnergyTicks = Math.max(0, elytraEnergyTicks - 1);
            elytraEnergyDySum *= 0.85;
            elytraEnergyUpTicks = Math.max(0, elytraEnergyUpTicks - 1);
        }

        boolean bobHover = elytraEnergyTicks >= 24 && elytraEnergyUpTicks >= 12 && elytraEnergyDySum >= -0.12;
        if (elytraHoverStreak >= 14 || elytraClimbStreak >= 16 || bobHover) {
            lastElytraViolated = true;
            String reason = elytraHoverStreak >= 14 ? "elytra-hover"
                : (elytraClimbStreak >= 16 ? "elytra-climb" : "elytra-bob-hover");
            int streak = elytraHoverStreak >= 14 ? elytraHoverStreak
                : (elytraClimbStreak >= 16 ? elytraClimbStreak : elytraEnergyTicks);
            elytraHoverStreak = 0;
            elytraClimbStreak = 0;
            elytraEnergyTicks = 0;
            elytraEnergyDySum = 0.0;
            elytraEnergyUpTicks = 0;
            if ((nowMs - lastFlyAlertMs) >= cfg.alertCooldownMs) {
                lastFlyAlertMs = nowMs;
                return "FLY (" + reason + ", streak=" + streak + "t, dy=" + round2(lastDy) + ")";
            }
        }
        return null;
    }

    /**
     * Grant velocity grace that stays alive while the player remains airborne from a real
     * server-verified launch (Wind Burst, Wind Charge, Spear Lunge, TNT, End Crystals, Mace).
     * Capped by {@code maxAirCapTicks} so a launch can never be abused indefinitely.
     */
    public void grantVelocityGrace(int ticks, int maxAirCapTicks) {
        grantVelocityGrace(ticks);
        if (maxAirCapTicks > this.launchGraceCapTicks) {
            this.launchGraceCapTicks = maxAirCapTicks;
        }
        this.leftGroundAfterLaunch = false;
    }

    /**
     * Keeps velocity grace active for the true airtime of a server-verified impulse launch
     * (e.g. Wind Burst II/III or Spear Lunge + Mace dive) and clears promptly after landing.
     */
    public void extendLaunchGraceWhileAirborne(boolean serverGround, boolean serverImpulseActive) {
        if (serverImpulseActive) {
            this.knockbackGraceTicks = Math.max(this.knockbackGraceTicks, 24);
            if (this.launchGraceCapTicks < 120) {
                this.launchGraceCapTicks = 120;
            }
            this.hoverStreak = 0;
            this.ascendStreak = 0;
            this.speedStreak = 0;
            this.noFallSpoofTicks = 0;
        }
        if (!serverGround) {
            if (this.launchGraceCapTicks > 0) {
                this.leftGroundAfterLaunch = true;
                this.launchGraceCapTicks--;
                this.knockbackGraceTicks = Math.max(this.knockbackGraceTicks, 12);
            }
        } else if (this.leftGroundAfterLaunch) {
            this.launchGraceCapTicks = 0;
            this.leftGroundAfterLaunch = false;
        } else if (this.launchGraceCapTicks > 0) {
            this.launchGraceCapTicks = Math.max(0, this.launchGraceCapTicks - 4);
        }
    }

    public void recordMovePacketTime(long nowMs) {
        synchronized (timerLock) {
            pktTimesMs[pktHead] = nowMs;
            pktHead = (pktHead + 1) % pktTimesMs.length;
            if (pktCount < pktTimesMs.length) pktCount++;
        }
    }

    public void notifyServerTeleport() {
        this.teleportAllowance = 2;
    }

    public CheckAction tick(
        PhysicsConfig cfg,
        double x, double y, double z,
        boolean clientOnGround,
        boolean serverGround,
        boolean inLiquid,
        boolean onClimbable,
        boolean isGliding,
        boolean isVehicle,
        boolean allowFlight,
        boolean hasLevitation,
        boolean hasSlowFalling,
        int speedAmp,
        int jumpAmp,
        boolean hurtActive,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        if (!cfg.enabled) {
            updateLastPos(x, y, z);
            return CheckAction.NONE;
        }

        if (!initialized) {
            reset(x, y, z, 25);
            return CheckAction.NONE;
        }

        double dx = x - lastX;
        double dy = y - lastY;
        double dz = z - lastZ;
        double horizSpeed = Math.hypot(dx, dz);
        updateLastPos(x, y, z);
        this.prevDy = this.lastDy;
        this.lastDy = dy;
        this.lastHorizSpeed = horizSpeed;

        // Only trigger knockback grace on the rising edge of hurtActive so periodic damage
        // (fire, cactus, poison, wither, drown) cannot grant indefinite Fly/NoFall immunity.
        if (hurtActive && !prevHurtActive) {
            knockbackGraceTicks = Math.max(knockbackGraceTicks, 18);
        } else if (knockbackGraceTicks > 0) {
            knockbackGraceTicks--;
        }
        prevHurtActive = hurtActive;

        boolean hardExempt = inLiquid || onClimbable || isGliding || isVehicle
            || allowFlight || hasLevitation || hasSlowFalling;

        if (hardExempt) {
            exemptTailTicks = Math.max(exemptTailTicks, isGliding ? 30 : 15);
            trackedFallDist = 0.0;
            noFallSpoofTicks = 0;
            airTicks = 0;
            hoverStreak = 0;
            ascendStreak = 0;
            speedStreak = 0;
            if (serverGround) {
                safeX = x; safeY = y; safeZ = z; hasSafePos = true;
            }
            return CheckAction.NONE;
        }
        if (exemptTailTicks > 0) {
            exemptTailTicks--;
        }

        if (graceTicks > 0) {
            graceTicks--;
            if (serverGround) {
                safeX = x; safeY = y; safeZ = z; hasSafePos = true;
            }
            return CheckAction.NONE;
        }

        if (serverMspt > cfg.maxMsptGrace) {
            hoverStreak = Math.max(0, hoverStreak - 1);
            ascendStreak = Math.max(0, ascendStreak - 1);
            speedStreak = Math.max(0, speedStreak - 1);
            timerStreak = Math.max(0, timerStreak - 1);
            return CheckAction.NONE;
        }

        // Ignore huge single-tick jumps ONLY when accompanied by a server teleport/grace;
        // otherwise keep trackedFallDist so >6 b/t blink/vclip cannot wipe NoFall state.
        if (horizSpeed > 6.0 || Math.abs(dy) > 6.0) {
            if (teleportAllowance > 0) {
                teleportAllowance--;
                trackedFallDist = 0.0;
                airTicks = 0;
                hoverStreak = 0;
                ascendStreak = 0;
            } else if (dy < 0.0) {
                trackedFallDist += -dy;
            }
            return CheckAction.NONE;
        }
        if (teleportAllowance > 0) {
            teleportAllowance--;
        }

        String alert = null;
        boolean doSetback = false;
        double enforceFallDist = 0.0;

        // === 1. Ground & NoFall tracking ===
        if (serverGround) {
            if (cfg.nofallEnabled && cfg.nofallEnforceDamage
                && noFallSpoofTicks >= 2 && trackedFallDist >= 3.5) {
                enforceFallDist = trackedFallDist;
                if (nowMs - lastNoFallAlertMs >= cfg.alertCooldownMs) {
                    lastNoFallAlertMs = nowMs;
                    alert = "NOFALL (spoofed onGround, fall=" + round1(trackedFallDist) + "b)";
                }
            }
            safeX = x;
            safeY = y;
            safeZ = z;
            hasSafePos = true;
            trackedFallDist = 0.0;
            noFallSpoofTicks = 0;
            airTicks = 0;
            hoverStreak = 0;
            ascendStreak = 0;
            speedStreak = 0;
        } else {
            airTicks++;
            if (dy < 0.0) {
                trackedFallDist += -dy;
            }

            // Detect client claiming onGround=true while airborne and falling
            if (cfg.nofallEnabled && clientOnGround && dy < -0.08 && knockbackGraceTicks == 0) {
                noFallSpoofTicks++;
                if (noFallSpoofTicks >= 3 && nowMs - lastNoFallAlertMs >= cfg.alertCooldownMs) {
                    lastNoFallAlertMs = nowMs;
                    alert = "NOFALL (onGround=true in air, fall=" + round1(trackedFallDist) + "b, ticks=" + noFallSpoofTicks + ")";
                }
            }

            // === 2. Fly / Hover / Illegal Ascent ===
            if (cfg.flyEnabled && knockbackGraceTicks == 0 && exemptTailTicks == 0) {
                int minAir = cfg.flyHoverMinAirTicks + (jumpAmp >= 0 ? (jumpAmp + 1) * 3 : 0);
                if (airTicks >= minAir && dy >= -0.06 && dy <= 0.12) {
                    hoverStreak++;
                } else if (dy < -0.15) {
                    hoverStreak = Math.max(0, hoverStreak - 2);
                }

                // Only count upward motion that defies gravity (real Fly ascend), not natural ballistic deceleration
                if (airTicks >= minAir && dy > 0.06 && dy >= prevDy - 0.02) {
                    ascendStreak++;
                } else {
                    ascendStreak = Math.max(0, ascendStreak - 1);
                }

                if (hoverStreak >= cfg.flyHoverStreak || ascendStreak >= cfg.flyAscendStreak) {
                    doSetback = cfg.cancelViolations && cfg.enableSetback && hasSafePos;
                    String reason = ascendStreak >= cfg.flyAscendStreak ? "ascend" : "hover";
                    if (nowMs - lastFlyAlertMs >= cfg.alertCooldownMs) {
                        lastFlyAlertMs = nowMs;
                        alert = "FLY (" + reason + ", air=" + airTicks + "t, dy=" + round2(dy) + ")";
                    }
                    hoverStreak = 0;
                    ascendStreak = 0;
                }
            }

            // === 3. Blatant airborne horizontal speed ===
            if (cfg.speedEnabled && knockbackGraceTicks == 0 && exemptTailTicks == 0) {
                double maxAirSpeed = 0.56 * (1.0 + (speedAmp >= 0 ? 0.25 * (speedAmp + 1) : 0.0))
                    + (pingMs > 120f ? 0.25 : 0.10);
                if (airTicks >= 4 && horizSpeed > maxAirSpeed) {
                    speedStreak++;
                    if (speedStreak >= cfg.speedStreak) {
                        doSetback = doSetback || (cfg.cancelViolations && cfg.enableSetback && hasSafePos);
                        if (nowMs - lastSpeedAlertMs >= cfg.alertCooldownMs) {
                            lastSpeedAlertMs = nowMs;
                            alert = "SPEED (air=" + round2(horizSpeed) + "b/t > " + round2(maxAirSpeed) + ")";
                        }
                        speedStreak = 0;
                    }
                } else {
                    speedStreak = Math.max(0, speedStreak - 1);
                }
            }
        }

        // === 4. Packet Timer check ===
        if (cfg.timerEnabled && pingMs < 350f) {
            int localCount;
            long oldestMs;
            synchronized (timerLock) {
                localCount = pktCount;
                oldestMs = localCount >= 32
                    ? pktTimesMs[(pktHead - localCount + pktTimesMs.length) % pktTimesMs.length]
                    : 0L;
            }
            if (localCount >= 32) {
                long elapsedMs = nowMs - oldestMs;
                if (elapsedMs >= 700L && elapsedMs <= 6000L) {
                    double pps = (localCount - 1) * 1000.0 / elapsedMs;
                    if (pps > cfg.maxMovePacketsPerSec) {
                        timerStreak++;
                        if (timerStreak >= 6) {
                            doSetback = doSetback || (cfg.cancelViolations && cfg.enableSetback && hasSafePos);
                            if (nowMs - lastTimerAlertMs >= cfg.alertCooldownMs) {
                                lastTimerAlertMs = nowMs;
                                if (alert == null) {
                                    alert = "TIMER (" + round1(pps) + " pkt/s)";
                                }
                            }
                            timerStreak = 0;
                        }
                    } else {
                        timerStreak = Math.max(0, timerStreak - 1);
                    }
                }
            }
        }

        if (alert == null && !doSetback && enforceFallDist <= 0.0) {
            return CheckAction.NONE;
        }
        return new CheckAction(alert, doSetback, safeX, safeY, safeZ, enforceFallDist);
    }

    public String checkReach(PhysicsConfig cfg, float eyeToBoxDist, float pingMs, long nowMs) {
        return checkReach(cfg, eyeToBoxDist, pingMs, nowMs, 3.0f);
    }

    /**
     * Checks combat reach relative to the player's true allowed base reach
     * (vanilla default 3.0, or higher for MC 26.4.1 spears via DataComponents.ATTACK_RANGE
     * and Attributes.ENTITY_INTERACTION_RANGE). Adds bounded tolerance during active velocity
     * launches (Spear Lunge / Wind Burst / Wind Charge / TNT / Crystals) and steep Mace dives
     * so 1-tick relative motion never false-flags.
     */
    public String checkReach(PhysicsConfig cfg, float eyeToBoxDist, float pingMs, long nowMs, float allowedBaseReach) {
        return checkReach(cfg, eyeToBoxDist, pingMs, 0f, nowMs, allowedBaseReach);
    }

    /**
     * Checks combat reach with server-lag ({@code serverMspt}) grace.
     * Skips cleanly during server lag spikes to avoid false positives.
     */
    public String checkReach(PhysicsConfig cfg, float eyeToBoxDist, float pingMs, float serverMspt, long nowMs, float allowedBaseReach) {
        lastReachViolated = false;
        if (!cfg.enabled || !cfg.reachEnabled || serverMspt > cfg.maxMsptGrace) return null;
        float baseLimit = pingMs > 180f ? cfg.maxReachHighPing : cfg.maxReach;
        float extra = Math.max(0f, allowedBaseReach - 3.0f);
        boolean launchActive = knockbackGraceTicks > 0 || launchGraceCapTicks > 0 || exemptTailTicks > 0;
        float launchMargin = launchActive ? 0.85f : 0f;
        double speed3d = Math.sqrt(lastHorizSpeed * lastHorizSpeed + lastDy * lastDy);
        // 1-tick relative motion margin only when genuinely moving faster than sprint-jump (0.55 b/t)
        float speedMargin = speed3d > 0.55 ? (float) Math.min(1.65, speed3d - 0.55) : 0f;
        float motionMargin = launchActive
            ? Math.min(1.85f, Math.max(launchMargin, speedMargin) + Math.min(launchMargin, speedMargin) * 0.25f)
            : speedMargin;
        float limit = baseLimit + extra + motionMargin;
        if (eyeToBoxDist > limit) {
            lastReachViolated = true;
            if ((nowMs - lastReachAlertMs) >= cfg.alertCooldownMs) {
                lastReachAlertMs = nowMs;
                return "REACH (" + round2(eyeToBoxDist) + "b > " + round2(limit) + "b)";
            }
        }
        return null;
    }

    /**
     * Checks combat Hitboxes expansion by verifying the player's look ray actually passes
     * near the target's real bounding box (works even during Mace/Spear/Wind Burst launches).
     */
    public String checkHitbox(
        PhysicsConfig cfg,
        float rayMissDist,
        float centerDist,
        float extraHitboxMargin,
        float lastAngVelDeg,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        lastHitboxViolated = false;
        if (!cfg.enabled || !cfg.hitboxEnabled || serverMspt > cfg.maxMsptGrace) {
            return null;
        }
        // Very close-range body hits can legitimately flick past center while overlapping slightly
        if (centerDist <= 1.85f && rayMissDist < 1.25f) {
            return null;
        }
        if (lastHitboxFlagMs > 0L && (nowMs - lastHitboxFlagMs) > 15_000L) {
            hitboxStreak = 0;
        }

        double speed3d = Math.sqrt(lastHorizSpeed * lastHorizSpeed + lastDy * lastDy);
        float pingTol = pingMs > 200f ? 0.55f : (pingMs > 120f ? 0.30f : 0.12f);
        float speedTol = (float) Math.min(1.0, speed3d * 0.45);
        float flickTol = lastAngVelDeg > 25f ? (float) Math.min(0.45, (lastAngVelDeg - 25f) * 0.012f) : 0f;
        float limit = cfg.hitboxMaxMiss + Math.max(0f, extraHitboxMargin) + pingTol + speedTol + flickTol;

        if (rayMissDist > limit) {
            lastHitboxFlagMs = nowMs;
            // Massive impossible expansion counts faster
            hitboxStreak += (rayMissDist > limit + 1.1f) ? 2 : 1;
            if (hitboxStreak >= Math.max(1, cfg.hitboxStreak) || nowMs < hitboxBlockUntilMs) {
                lastHitboxViolated = true;
                hitboxBlockUntilMs = nowMs + 2_500L;
                if ((nowMs - lastHitboxAlertMs) >= cfg.alertCooldownMs) {
                    lastHitboxAlertMs = nowMs;
                    int s = hitboxStreak;
                    hitboxStreak = 0;
                    return "HITBOX (miss=" + round2(rayMissDist) + "b > " + round2(limit) + "b, streak=" + s + ")";
                }
            }
        } else {
            hitboxStreak = Math.max(0, hitboxStreak - 1);
        }
        return null;
    }

    /**
     * Checks NoSlow cheats: sustained high ground speed while actively using an item
     * whose vanilla {@code UseEffects} component actually slows the player down
     * (eating, drinking, shield blocking, bow/crossbow charging).
     */
    public String checkNoSlow(
        PhysicsConfig cfg,
        boolean usingItem,
        int ticksUsingItem,
        boolean serverGround,
        boolean inLiquid,
        boolean isGliding,
        boolean isVehicle,
        int speedAmp,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        return checkNoSlow(
            cfg, usingItem, ticksUsingItem, serverGround, inLiquid, isGliding, isVehicle,
            speedAmp, pingMs, serverMspt, nowMs, 0.2f, false
        );
    }

    /**
     * Component-aware NoSlow check honoring MC 26.4.1 {@code DataComponents.USE_EFFECTS}.
     * Items that allow full-speed use or sprinting while held (such as spears, which set
     * {@code canSprint=true, speedMultiplier=1.0f}) are exempt and reset the streak.
     */
    public String checkNoSlow(
        PhysicsConfig cfg,
        boolean usingItem,
        int ticksUsingItem,
        boolean serverGround,
        boolean inLiquid,
        boolean isGliding,
        boolean isVehicle,
        int speedAmp,
        float pingMs,
        float serverMspt,
        long nowMs,
        float useSpeedMultiplier,
        boolean useCanSprint
    ) {
        lastNoSlowViolated = false;
        if (!cfg.enabled || !cfg.noSlowEnabled || !usingItem || ticksUsingItem < cfg.noSlowMinUseTicks
            || !serverGround || inLiquid || isGliding || isVehicle
            || graceTicks > 0 || knockbackGraceTicks > 0 || serverMspt > cfg.maxMsptGrace
            || Float.isNaN(useSpeedMultiplier) || useCanSprint || useSpeedMultiplier >= 0.95f) {
            noSlowStreak = 0;
            return null;
        }
        float clampedUseMult = Math.max(0.0f, Math.min(1.0f, useSpeedMultiplier));
        double baseMaxUseSpeed = clampedUseMult > 0.2f
            ? (0.19 + (clampedUseMult - 0.2) * 0.22)
            : 0.19;
        double speedMult = 1.0 + (speedAmp >= 0 ? 0.25 * (speedAmp + 1) : 0.0);
        double maxUseSpeed = baseMaxUseSpeed * speedMult + (pingMs > 150f ? 0.04 : 0.0);
        if (lastHorizSpeed > maxUseSpeed) {
            noSlowStreak++;
            if (noSlowStreak >= Math.max(1, cfg.noSlowStreak)) {
                lastNoSlowViolated = true;
                if ((nowMs - lastNoSlowAlertMs) >= cfg.alertCooldownMs) {
                    lastNoSlowAlertMs = nowMs;
                    int s = noSlowStreak;
                    noSlowStreak = 0;
                    return "NOSLOW (speed=" + round2(lastHorizSpeed) + "b/t > " + round2(maxUseSpeed) + ", streak=" + s + "t)";
                }
            }
        } else {
            noSlowStreak = Math.max(0, noSlowStreak - 1);
        }
        return null;
    }

    /**
     * Records a server-sent velocity/impulse packet (knockback, Wind Burst, Wind Charge, explosion)
     * so {@link #checkVelocity} can verify blatant Anti-KB over a ping-compensated window.
     * Keeps the current pending check alive if one is already running so spam-hits cannot bypass it.
     */
    public synchronized void recordExpectedVelocity(PhysicsConfig cfg, double vx, double vy, double vz, float pingMs) {
        if (!initialized || !cfg.enabled || !cfg.velocityEnabled || pendingVel) {
            return;
        }
        if (Double.isNaN(vx) || Double.isNaN(vy) || Double.isNaN(vz)
            || Double.isInfinite(vx) || Double.isInfinite(vy) || Double.isInfinite(vz)) {
            return;
        }
        double velH = Math.hypot(vx, vz);
        if (velH < cfg.velocityMinExpectedH && vy < cfg.velocityMinExpectedY) {
            return;
        }
        if (velH > 1e-4) {
            velDirX = vx / velH;
            velDirZ = vz / velH;
        } else {
            velDirX = 0.0;
            velDirZ = 0.0;
        }
        velExpX = vx;
        velExpZ = vz;
        velExpH = velH;
        velExpY = vy;
        velStartX = lastX;
        velStartY = lastY;
        velStartZ = lastZ;
        velInitialDy = lastDy;
        velBestProjH = 0.0;
        velBestDy = 0.0;
        int waitTicks = Math.max(2, Math.min(12, Math.round(Math.max(0f, pingMs) / 50f) + 2));
        velRemainingTicks = waitTicks + 6;
        pendingVel = true;
    }

    public synchronized boolean hasPendingVelocity() {
        return pendingVel;
    }

    public synchronized float getPendingVelMag() {
        if (!pendingVel) return 0f;
        return FeatureSchema.clamp((float) Math.hypot(velExpH, Math.max(0.0, velExpY)), 0f, 4.0f);
    }

    public synchronized void markSkipNextExpectedVelocity(long nowMs) {
        this.skipVelRecordUntilMs = nowMs + 1_000L;
        this.pendingVel = false;
    }

    public synchronized boolean consumeSkipExpectedVelocity(long nowMs) {
        if (skipVelRecordUntilMs > 0L && nowMs <= skipVelRecordUntilMs) {
            skipVelRecordUntilMs = 0L;
            return true;
        }
        return false;
    }

    /**
     * Records an exact self-sent velocity vector so async Netty outbound hooks skip ONLY
     * our own re-applied knockback packet without swallowing unrelated knockback packets.
     */
    public synchronized void markSkipExpectedVelocity(double vx, double vy, double vz, long nowMs) {
        this.skipVecX[skipVecCursor] = vx;
        this.skipVecY[skipVecCursor] = vy;
        this.skipVecZ[skipVecCursor] = vz;
        this.skipVecUntilMs[skipVecCursor] = nowMs + 1_000L;
        this.skipVecCursor = (skipVecCursor + 1) % SKIP_RING_SIZE;
        this.pendingVel = false;
    }

    public synchronized boolean consumeSkipExpectedVelocity(double vx, double vy, double vz, long nowMs) {
        for (int i = 0; i < SKIP_RING_SIZE; i++) {
            long until = skipVecUntilMs[i];
            if (until > 0L && nowMs <= until
                && Math.abs(vx - skipVecX[i]) < 1e-3
                && Math.abs(vy - skipVecY[i]) < 1e-3
                && Math.abs(vz - skipVecZ[i]) < 1e-3) {
                skipVecUntilMs[i] = 0L;
                return true;
            }
        }
        if (skipVelRecordUntilMs > 0L && nowMs <= skipVelRecordUntilMs) {
            skipVelRecordUntilMs = 0L;
            return true;
        }
        return false;
    }

    public synchronized boolean wasLastVelocityViolated() {
        return lastVelocityViolated;
    }

    public synchronized double getLastVelReapplyX() { return lastVelReapplyX; }
    public synchronized double getLastVelReapplyY() { return lastVelReapplyY; }
    public synchronized double getLastVelReapplyZ() { return lastVelReapplyZ; }

    public synchronized double getPendingVelDirX() {
        return velDirX;
    }

    public synchronized double getPendingVelDirZ() {
        return velDirZ;
    }

    /**
     * Conservative blatant-only Velocity / Anti-KB check.
     * Strictly exempts walls/ceilings, liquids, climbables, special blocks (webs/honey/snow),
     * shield blocking, vehicles, elytra, high ping (>350ms), and server lag spikes.
     */
    public synchronized String checkVelocity(
        PhysicsConfig cfg,
        double x, double y, double z,
        boolean ceilingBlocked,
        boolean wallBlocked,
        boolean inLiquid,
        boolean onClimbable,
        boolean isGliding,
        boolean isVehicle,
        boolean allowFlight,
        boolean hasLevitation,
        boolean hasSlowFalling,
        boolean inSpecialBlock,
        boolean isBlocking,
        float pingMs,
        float serverMspt,
        long nowMs
    ) {
        lastVelocityViolated = false;
        if (lastVelocityFlagMs > 0L && (nowMs - lastVelocityFlagMs) > 25_000L) {
            velocityStreak = 0;
        }
        if (!pendingVel) {
            return null;
        }
        if (!cfg.enabled || !cfg.velocityEnabled
            || inLiquid || onClimbable || isGliding || isVehicle || allowFlight
            || hasLevitation || hasSlowFalling || inSpecialBlock || isBlocking
            || graceTicks > 0 || serverMspt > cfg.maxMsptGrace || pingMs > 350f || Float.isNaN(pingMs)) {
            pendingVel = false;
            return null;
        }

        double dy = y - velStartY;
        double projH = (x - velStartX) * velDirX + (z - velStartZ) * velDirZ;
        if (dy > velBestDy) velBestDy = dy;
        if (projH > velBestProjH) velBestProjH = projH;

        velRemainingTicks--;
        if (velRemainingTicks > 0) {
            return null;
        }
        pendingVel = false;

        boolean checkY = velExpY >= cfg.velocityMinExpectedY && !ceilingBlocked && velInitialDy >= -0.25;
        boolean checkH = velExpH >= cfg.velocityMinExpectedH && !wallBlocked;
        if (!checkY && !checkH) {
            return null;
        }

        double yRatio = checkY ? (velBestDy / velExpY) : 1.0;
        double hRatio = checkH ? (velBestProjH / velExpH) : 1.0;

        // Clear/decay streak when player actually takes reasonable knockback
        if ((checkY && yRatio >= 0.45) || (checkH && hRatio >= 0.45)) {
            velocityStreak = Math.max(0, velocityStreak - 1);
            return null;
        }

        boolean yFailed = checkY && yRatio <= cfg.velocityMaxRatio;
        // Horizontal-only failure only counts for huge blasts (>=0.50 b/t) reduced to <=0.05b in open air
        boolean hBlastFailed = checkH && velExpH >= 0.50 && velBestProjH <= 0.05;
        if (yFailed || hBlastFailed) {
            velocityStreak++;
            lastVelocityFlagMs = nowMs;
            if (velocityStreak >= Math.max(1, cfg.velocityStreak) || nowMs < velocityBlockUntilMs) {
                lastVelocityViolated = true;
                velocityBlockUntilMs = nowMs + 3_000L;
                lastVelReapplyX = velExpX;
                lastVelReapplyY = velExpY;
                lastVelReapplyZ = velExpZ;
                if ((nowMs - lastVelocityAlertMs) >= cfg.alertCooldownMs) {
                    int s = velocityStreak;
                    velocityStreak = 0;
                    lastVelocityAlertMs = nowMs;
                    return "VELOCITY (ignored KB, streak=" + s + ", dy=" + round2(velBestDy) + "/" + round2(velExpY)
                        + "b, h=" + round2(velBestProjH) + "/" + round2(velExpH) + "b)";
                }
            }
        }
        return null;
    }

    public String checkFastBreak(PhysicsConfig cfg, float actualTicks, float expectedTicks, long nowMs) {
        return checkFastBreak(cfg, actualTicks, expectedTicks, 0f, 0f, nowMs);
    }

    /**
     * Checks FastBreak with server-lag ({@code serverMspt}) grace and mild ping tolerance.
     */
    public String checkFastBreak(PhysicsConfig cfg, float actualTicks, float expectedTicks, float pingMs, float serverMspt, long nowMs) {
        lastFastBreakViolated = false;
        if (!cfg.enabled || !cfg.fastBreakEnabled) return null;
        if (serverMspt > cfg.maxMsptGrace) {
            fastBreakStreak = Math.max(0, fastBreakStreak - 1);
            return null;
        }
        if (expectedTicks < cfg.minExpectedBreakTicks) {
            fastBreakStreak = 0;
            return null;
        }
        float pingTol = 0f;
        if (pingMs > 120f) {
            pingTol = Math.min(0.15f, (pingMs - 120f) / 200f * 0.15f);
        }
        float minRatio = Math.max(0.25f, cfg.minBreakRatio - pingTol);
        float ratio = actualTicks / expectedTicks;
        if (ratio < minRatio) {
            fastBreakStreak++;
            if (fastBreakStreak >= cfg.fastBreakStreak || nowMs < fastBreakBlockUntilMs) {
                lastFastBreakViolated = true;
                fastBreakBlockUntilMs = nowMs + 2_500L;
                if ((nowMs - lastBreakAlertMs) >= cfg.alertCooldownMs) {
                    lastBreakAlertMs = nowMs;
                    fastBreakStreak = 0;
                    return "FASTBREAK (ratio=" + round2(ratio) + ", " + round1(actualTicks) + "/" + round1(expectedTicks) + "t)";
                }
            }
        } else {
            fastBreakStreak = Math.max(0, fastBreakStreak - 1);
        }
        return null;
    }

    public boolean wasLastReachViolated() { return lastReachViolated; }
    public boolean wasLastHitboxViolated() { return lastHitboxViolated; }
    public boolean wasLastFastBreakViolated() { return lastFastBreakViolated; }
    public boolean wasLastNoSlowViolated() { return lastNoSlowViolated; }
    public boolean wasLastElytraViolated() { return lastElytraViolated; }
    public boolean hasSafePos() { return hasSafePos; }
    public double getSafeX() { return safeX; }
    public double getSafeY() { return safeY; }
    public double getSafeZ() { return safeZ; }

    public synchronized void markCancelAttack(int entityId, long nowMs) {
        this.pendingCancelAttackEntityId = entityId;
        this.pendingCancelAttackUntilMs = nowMs + 1_000L;
    }

    public synchronized boolean consumeCancelAttack(int entityId, long nowMs) {
        if (pendingCancelAttackEntityId == entityId && nowMs <= pendingCancelAttackUntilMs) {
            pendingCancelAttackEntityId = -1;
            return true;
        }
        return false;
    }

    public synchronized void clearPendingCancelBreak() {
        this.hasPendingCancelBreak = false;
    }

    public synchronized void markCancelBreak(int x, int y, int z, long nowMs) {
        this.hasPendingCancelBreak = true;
        this.pendingCancelBreakX = x;
        this.pendingCancelBreakY = y;
        this.pendingCancelBreakZ = z;
        this.pendingCancelBreakUntilMs = nowMs + 300L;
    }

    public synchronized boolean consumeCancelBreak(int x, int y, int z, long nowMs) {
        if (hasPendingCancelBreak && nowMs <= pendingCancelBreakUntilMs
            && pendingCancelBreakX == x && pendingCancelBreakY == y && pendingCancelBreakZ == z) {
            hasPendingCancelBreak = false;
            return true;
        }
        return false;
    }

    private void updateLastPos(double x, double y, double z) {
        this.lastX = x;
        this.lastY = y;
        this.lastZ = z;
    }

    private static String round1(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static String round2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    public record CheckAction(
        String alertDetail,
        boolean setback,
        double setbackX,
        double setbackY,
        double setbackZ,
        double enforceFallDistance
    ) {
        public static final CheckAction NONE = new CheckAction(null, false, 0, 0, 0, 0);
    }
}
