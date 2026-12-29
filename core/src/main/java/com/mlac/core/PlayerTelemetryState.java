package com.mlac.core;

/**
 * Per-player 64-tick sliding-window ring buffer and feature extractor.
 * All writes are O(1) and allocation-free on the server main thread.
 */
public final class PlayerTelemetryState {
    private final java.util.UUID playerId;
    private String playerName;

    // Ring buffer storing WINDOW_SIZE rows of NUM_FEATURES floats
    private final float[] ring = new float[FeatureSchema.WINDOW_FLOATS];
    private int writeRow = 0;
    private int filledRows = 0;
    private int ticksSinceEval = 0;
    private int initialEvalOffset = 0;
    private volatile boolean removed = false;
    private long serverTickCounter = 0;

    // Previous kinematic state
    private boolean initialized = false;
    private double lastX, lastY, lastZ;
    private float lastDeltaY = 0f;
    private float lastYaw = 0f, lastPitch = 0f;
    private float lastAngVel = 0f;
    private float lastAngAccel = 0f;
    private final GcdTracker gcdTracker = new GcdTracker();

    // Per-tick event accumulators (flushed each server tick)
    private double pendingX, pendingY, pendingZ;
    private float pendingYaw, pendingPitch;
    private boolean pendingHasPos = false;
    private boolean pendingHasRot = false;
    private boolean pendingOnGround = true;
    private boolean lastClientOnGround = true;
    private boolean pendingHorizCollision = false;
    private long lastMovePacketNs = 0L;
    private int movePacketsThisTick = 0;
    private float packetIntervalAccumMs = 0f;
    private int packetIntervalSamples = 0;
    private float lastPacketIntervalMs = 50f;

    // Combat accumulators
    private boolean attackedThisTick = false;
    private long lastAttackTick = -100;
    private float pendingTargetDist = 0f;
    private float pendingTargetAngleDelta = 0f;
    private int ticksSinceCombat = 100;

    // Mining & world interaction accumulators
    private long breakStartTick = -1;
    private float breakExpectedTicks = 1.0f;
    private boolean breakCompletedThisTick = false;
    private float pendingBreakRatio = 0f;
    private long lastBreakCompleteTick = -100;
    private boolean placedThisTick = false;
    private float pendingPlaceAngleSnap = 0f;
    private int slotSwitchesThisTick = 0;

    // Grace ticks after teleport / respawn / gamemode change
    private int graceTicksRemaining = 20;

    // Last completed break timings for instant deterministic FastBreak check
    private float lastBreakActualTicks = 0f;
    private float lastBreakExpectedTicks = 0f;

    // Recording label override ("legit" or "cheat", null = disabled)
    private volatile String recordLabel = null;
    private volatile String recordSessionId = null;
    // Bounded FIFO ring preserving Netty-thread click arrival timestamps during single-tick bursts
    private final Object clickTimeLock = new Object();
    private final long[] clickTimeRing = new long[16];
    private int clickTimeHead = 0;
    private int clickTimeCount = 0;
    // Suppresses ML submission after server-verified velocity launches (Spear Lunge, Wind Burst/Charge, TNT, Crystals)
    private int mlVelocitySuppressTicks = 0;
    private int mlAirborneSuppressCapTicks = 0;
    private int mlFireworkSuppressTicks = 0;
    private boolean leftGroundDuringLaunch = false;
    private long lastLungeSpearMs = -1_000_000L;

    /**
     * Immutable per-player snapshot refreshed once per server tick on the main thread
     * so Netty I/O threads never read non-thread-safe ServerPlayer/ServerLevel fields.
     */
    public record NettySnapshot(
        int entityId,
        double x, double y, double z,
        float yaw,
        float pingMs,
        float serverMspt,
        boolean isNether,
        boolean isOverworld,
        int minY,
        int sectionCount,
        Object chunkContainerFactory
    ) {}

    private volatile NettySnapshot nettySnapshot = null;

    // Scorer, deterministic physics, RTT tracker, and specialist trackers (v1.5)
    private final WindowScorer scorer;
    private final RttTracker rttTracker = new RttTracker();
    private final PhysicsState physics = new PhysicsState();
    private final MiningBehaviorTracker miningTracker = new MiningBehaviorTracker();
    private final BaritoneDetector baritoneDetector = new BaritoneDetector();
    private final AttributeSwapDetector attributeSwapDetector = new AttributeSwapDetector();
    private final ScaffoldDetector scaffoldDetector = new ScaffoldDetector();
    private final InventoryMacroDetector inventoryMacroDetector = new InventoryMacroDetector();
    private final HoneypotOreTrap honeypotTrap = new HoneypotOreTrap();
    private final HoneypotEspTrap honeypotEspTrap = new HoneypotEspTrap();

    public PlayerTelemetryState(java.util.UUID playerId, String playerName, ScoringConfig config) {
        this.playerId = playerId;
        this.playerName = playerName;
        this.scorer = new WindowScorer(config);
        int stride = Math.max(1, config != null ? config.inferenceStride : FeatureSchema.DEFAULT_STRIDE);
        this.initialEvalOffset = Math.floorMod(playerId.hashCode(), stride);
    }

    public int getInitialEvalOffset() {
        return initialEvalOffset;
    }

    public boolean isRemoved() {
        return removed;
    }

    public void markRemoved() {
        this.removed = true;
    }

    public synchronized void onMovePacket(
        double x, double y, double z, boolean hasPos,
        float yaw, float pitch, boolean hasRot,
        boolean onGround, boolean horizCollision, long nowNs
    ) {
        rttTracker.onClientPacket(nowNs);
        if (lastMovePacketNs > 0L) {
            float dtMs = (nowNs - lastMovePacketNs) / 1_000_000.0f;
            if (dtMs >= 0f && dtMs <= 500f) {
                packetIntervalAccumMs += dtMs;
                packetIntervalSamples++;
                lastPacketIntervalMs = dtMs;
            }
        }
        lastMovePacketNs = nowNs;
        movePacketsThisTick++;
        physics.recordMovePacketTime(PhysicsState.monotonicMs(nowNs));

        if (hasPos) {
            pendingX = x;
            pendingY = y;
            pendingZ = z;
            pendingHasPos = true;
        }
        if (hasRot) {
            pendingYaw = yaw;
            pendingPitch = pitch;
            pendingHasRot = true;
        }
        pendingOnGround = onGround;
        lastClientOnGround = onGround;
        pendingHorizCollision = horizCollision;
    }

    public synchronized boolean getLastClientOnGround() {
        return lastClientOnGround;
    }

    public synchronized void onAttack(float targetDist, float targetAngleDelta) {
        attackedThisTick = true;
        pendingTargetDist = FeatureSchema.clamp(targetDist, 0f, 12f);
        pendingTargetAngleDelta = FeatureSchema.clamp(targetAngleDelta, 0f, 180f);
        ticksSinceCombat = 0;
    }

    public synchronized void onStartBreak(float expectedTicks) {
        breakStartTick = serverTickCounter;
        breakExpectedTicks = Math.max(1.0f, expectedTicks);
    }

    public synchronized void onAbortBreak() {
        breakStartTick = -1;
    }

    public synchronized boolean onStopBreak() {
        if (breakStartTick >= 0) {
            float actualTicks = Math.max(1.0f, (float) (serverTickCounter - breakStartTick));
            // Instant-break blocks (expected <= 1.0) normalize cleanly to 1.0 so Haste II/Eff V never false-flags
            float ratio = breakExpectedTicks <= 1.0f ? 1.0f : (actualTicks / breakExpectedTicks);
            lastBreakActualTicks = actualTicks;
            lastBreakExpectedTicks = breakExpectedTicks;
            pendingBreakRatio = FeatureSchema.clamp(ratio, 0f, 4f);
            breakCompletedThisTick = true;
            breakStartTick = -1;
            return true;
        }
        return false;
    }

    public synchronized float getLastBreakActualTicks() { return lastBreakActualTicks; }
    public synchronized float getLastBreakExpectedTicks() { return lastBreakExpectedTicks; }
    public PhysicsState getPhysics() { return physics; }
    public MiningBehaviorTracker getMiningTracker() { return miningTracker; }
    public BaritoneDetector getBaritoneDetector() { return baritoneDetector; }
    public AttributeSwapDetector getAttributeSwapDetector() { return attributeSwapDetector; }
    public ScaffoldDetector getScaffoldDetector() { return scaffoldDetector; }
    public InventoryMacroDetector getInventoryMacroDetector() { return inventoryMacroDetector; }
    public void recordContainerClickNettyMs(long ms) {
        synchronized (clickTimeLock) {
            if (clickTimeCount == clickTimeRing.length) {
                // Overwrite oldest entry when ring is full (keeps memory strictly bounded)
                clickTimeRing[clickTimeHead] = ms;
                clickTimeHead = (clickTimeHead + 1) % clickTimeRing.length;
            } else {
                int tail = (clickTimeHead + clickTimeCount) % clickTimeRing.length;
                clickTimeRing[tail] = ms;
                clickTimeCount++;
            }
        }
    }

    public long consumeContainerClickNettyMs(long fallbackMs) {
        synchronized (clickTimeLock) {
            if (clickTimeCount == 0) {
                return fallbackMs;
            }
            long v = clickTimeRing[clickTimeHead];
            clickTimeHead = (clickTimeHead + 1) % clickTimeRing.length;
            clickTimeCount--;
            return v > 0L ? v : fallbackMs;
        }
    }
    public HoneypotOreTrap getHoneypotTrap() { return honeypotTrap; }
    public HoneypotEspTrap getHoneypotEspTrap() { return honeypotEspTrap; }

    public synchronized void onBlockPlace() {
        placedThisTick = true;
        if (pendingHasRot && initialized) {
            float dy = FeatureSchema.wrapDegrees(pendingYaw - lastYaw);
            float dp = pendingPitch - lastPitch;
            pendingPlaceAngleSnap = FeatureSchema.clamp((float) Math.hypot(dy, dp), 0f, 180f);
        }
    }

    public synchronized void onSlotSwitch() {
        slotSwitchesThisTick++;
    }

    public synchronized void onTeleportOrReset(double x, double y, double z, float yaw, float pitch, int graceTicks) {
        lastX = x;
        lastY = y;
        lastZ = z;
        lastDeltaY = 0f;
        lastYaw = yaw;
        lastPitch = pitch;
        lastAngVel = 0f;
        lastAngAccel = 0f;
        pendingHasPos = false;
        pendingHasRot = false;
        breakStartTick = -1;
        movePacketsThisTick = 0;
        packetIntervalAccumMs = 0f;
        packetIntervalSamples = 0;
        lastMovePacketNs = 0L;
        graceTicksRemaining = Math.max(graceTicksRemaining, graceTicks);
        mlVelocitySuppressTicks = 0;
        mlAirborneSuppressCapTicks = 0;
        mlFireworkSuppressTicks = 0;
        leftGroundDuringLaunch = false;
        initialized = true;
        gcdTracker.reset();
        scorer.reset();
        physics.reset(x, y, z, Math.max(15, graceTicks));
        baritoneDetector.reset();
    }

    /**
     * Flush one server tick into the 64-tick sliding ring buffer.
     * Returns true if the buffer is full and an inference stride has been reached.
     */
    public synchronized boolean flushTick(
        double fallbackX, double fallbackY, double fallbackZ,
        float fallbackYaw, float fallbackPitch,
        boolean fallbackOnGround,
        boolean inLiquid, boolean onClimbable, boolean isGliding, boolean isVehicle,
        boolean sprinting, boolean sneaking,
        float speedMod, float jumpMod,
        float pingMs, float serverMspt,
        int evalStride
    ) {
        return flushTick(
            fallbackX, fallbackY, fallbackZ,
            fallbackYaw, fallbackPitch,
            fallbackOnGround,
            inLiquid, onClimbable, isGliding, isVehicle,
            sprinting, sneaking,
            speedMod, jumpMod,
            pingMs, serverMspt,
            false, false, false, false,
            evalStride
        );
    }

    public synchronized boolean flushTick(
        double fallbackX, double fallbackY, double fallbackZ,
        float fallbackYaw, float fallbackPitch,
        boolean fallbackOnGround,
        boolean inLiquid, boolean onClimbable, boolean isGliding, boolean isVehicle,
        boolean sprinting, boolean sneaking,
        float speedMod, float jumpMod,
        float pingMs, float serverMspt,
        boolean hasLevitation, boolean hasSlowFalling, boolean inSpecialBlock, boolean hurtActive,
        int evalStride
    ) {
        return flushTick(
            fallbackX, fallbackY, fallbackZ,
            fallbackYaw, fallbackPitch,
            fallbackOnGround,
            inLiquid, onClimbable, isGliding, isVehicle,
            sprinting, sneaking,
            speedMod, jumpMod,
            pingMs, serverMspt,
            hasLevitation, hasSlowFalling, inSpecialBlock, hurtActive,
            false, 1.0f, physics.getPendingVelMag(),
            evalStride
        );
    }

    public synchronized boolean flushTick(
        double fallbackX, double fallbackY, double fallbackZ,
        float fallbackYaw, float fallbackPitch,
        boolean fallbackOnGround,
        boolean inLiquid, boolean onClimbable, boolean isGliding, boolean isVehicle,
        boolean sprinting, boolean sneaking,
        float speedMod, float jumpMod,
        float pingMs, float serverMspt,
        boolean hasLevitation, boolean hasSlowFalling, boolean inSpecialBlock, boolean hurtActive,
        boolean isUsingItem, float useSpeedMult, float expectedVelMag,
        int evalStride
    ) {
        serverTickCounter++;

        double curX = pendingHasPos ? pendingX : fallbackX;
        double curY = pendingHasPos ? pendingY : fallbackY;
        double curZ = pendingHasPos ? pendingZ : fallbackZ;
        float curYaw = pendingHasRot ? pendingYaw : fallbackYaw;
        float curPitch = pendingHasRot ? pendingPitch : fallbackPitch;
        boolean curOnGround = pendingHasPos ? pendingOnGround : fallbackOnGround;

        if (!initialized) {
            lastX = curX;
            lastY = curY;
            lastZ = curZ;
            lastYaw = curYaw;
            lastPitch = curPitch;
            initialized = true;
            clearTickAccumulators();
            return false;
        }

        if (graceTicksRemaining > 0) {
            graceTicksRemaining--;
            lastX = curX;
            lastY = curY;
            lastZ = curZ;
            lastYaw = curYaw;
            lastPitch = curPitch;
            lastDeltaY = 0f;
            lastAngVel = 0f;
            lastAngAccel = 0f;
            clearTickAccumulators();
            return false;
        }

        float dx = FeatureSchema.clamp((float) (curX - lastX), -4f, 4f);
        float dy = FeatureSchema.clamp((float) (curY - lastY), -4f, 4f);
        float dz = FeatureSchema.clamp((float) (curZ - lastZ), -4f, 4f);
        float horizSpeed = FeatureSchema.clamp((float) Math.hypot(dx, dz), 0f, 4f);
        float vertAccel = FeatureSchema.clamp(dy - lastDeltaY, -4f, 4f);

        float dYaw = FeatureSchema.clamp(FeatureSchema.wrapDegrees(curYaw - lastYaw), -180f, 180f);
        float dPitch = FeatureSchema.clamp(curPitch - lastPitch, -180f, 180f);
        float angVel = FeatureSchema.clamp((float) Math.hypot(dYaw, dPitch), 0f, 360f);
        float angAccel = FeatureSchema.clamp(angVel - lastAngVel, -360f, 360f);
        float angJerk = FeatureSchema.clamp(angAccel - lastAngAccel, -720f, 720f);
        float gcdErrYaw = gcdTracker.updateYaw(dYaw);
        float gcdErrPitch = gcdTracker.updatePitch(dPitch);

        float attackIntervalTicks = FeatureSchema.clamp((float) (serverTickCounter - lastAttackTick), 0f, 40f);
        if (attackedThisTick) {
            lastAttackTick = serverTickCounter;
        } else {
            ticksSinceCombat++;
        }

        float breakCadenceTicks = FeatureSchema.clamp((float) (serverTickCounter - lastBreakCompleteTick), 0f, 40f);
        if (breakCompletedThisTick) {
            lastBreakCompleteTick = serverTickCounter;
        }

        float avgPacketInterval = packetIntervalSamples > 0
            ? (packetIntervalAccumMs / packetIntervalSamples)
            : (movePacketsThisTick == 0 ? 100f : lastPacketIntervalMs);
        avgPacketInterval = FeatureSchema.clamp(avgPacketInterval, 0f, 500f);

        float moveFlags = (sprinting ? 1.0f : 0.0f)
            + (sneaking ? -0.5f : 0.0f)
            + (pendingHorizCollision ? 0.25f : 0.0f);

        int base = writeRow * FeatureSchema.NUM_FEATURES;
        ring[base + FeatureSchema.F_DELTA_X] = dx;
        ring[base + FeatureSchema.F_DELTA_Y] = dy;
        ring[base + FeatureSchema.F_DELTA_Z] = dz;
        ring[base + FeatureSchema.F_HORIZ_SPEED] = horizSpeed;
        ring[base + FeatureSchema.F_VERT_ACCEL] = vertAccel;
        ring[base + FeatureSchema.F_ON_GROUND] = curOnGround ? 1f : 0f;
        ring[base + FeatureSchema.F_IN_LIQUID] = inLiquid ? 1f : 0f;
        ring[base + FeatureSchema.F_ON_CLIMBABLE] = onClimbable ? 1f : 0f;
        ring[base + FeatureSchema.F_IS_GLIDING] = isGliding ? 1f : 0f;
        ring[base + FeatureSchema.F_IS_VEHICLE] = isVehicle ? 1f : 0f;
        ring[base + FeatureSchema.F_SPEED_MOD] = FeatureSchema.clamp(speedMod, 0.1f, 4.0f);
        ring[base + FeatureSchema.F_JUMP_MOD] = FeatureSchema.clamp(jumpMod, 0f, 5.0f);
        ring[base + FeatureSchema.F_MOVEMENT_FLAGS] = moveFlags;

        ring[base + FeatureSchema.F_DELTA_YAW] = dYaw;
        ring[base + FeatureSchema.F_DELTA_PITCH] = dPitch;
        ring[base + FeatureSchema.F_ANG_VEL] = angVel;
        ring[base + FeatureSchema.F_ANG_ACCEL] = angAccel;
        ring[base + FeatureSchema.F_ANG_JERK] = angJerk;
        ring[base + FeatureSchema.F_GCD_ERR_YAW] = gcdErrYaw;
        ring[base + FeatureSchema.F_GCD_ERR_PITCH] = gcdErrPitch;
        ring[base + FeatureSchema.F_ATTACK_FLAG] = attackedThisTick ? 1f : 0f;
        ring[base + FeatureSchema.F_ATTACK_INTERVAL] = attackIntervalTicks;
        ring[base + FeatureSchema.F_TARGET_DIST] = ticksSinceCombat <= 20 ? pendingTargetDist : 0f;
        ring[base + FeatureSchema.F_TARGET_ANGLE_DELTA] = ticksSinceCombat <= 20 ? pendingTargetAngleDelta : 0f;

        ring[base + FeatureSchema.F_BREAK_DURATION_RATIO] = breakCompletedThisTick ? pendingBreakRatio : 0f;
        ring[base + FeatureSchema.F_BREAK_COMPLETED] = breakCompletedThisTick ? 1f : 0f;
        ring[base + FeatureSchema.F_BREAK_CADENCE_TICKS] = breakCadenceTicks;
        ring[base + FeatureSchema.F_PLACE_ANGLE_SNAP] = placedThisTick ? pendingPlaceAngleSnap : 0f;
        ring[base + FeatureSchema.F_PLACE_FLAG] = placedThisTick ? 1f : 0f;
        ring[base + FeatureSchema.F_SLOT_SWITCH_COUNT] = FeatureSchema.clamp(slotSwitchesThisTick, 0f, 10f);
        ring[base + FeatureSchema.F_PING_MS] = FeatureSchema.clamp(pingMs, 0f, 1000f);
        ring[base + FeatureSchema.F_SERVER_MSPT] = FeatureSchema.clamp(serverMspt, 0f, 200f);
        ring[base + FeatureSchema.F_PACKET_INTERVAL_MS] = avgPacketInterval;
        ring[base + FeatureSchema.F_PACKETS_PER_TICK] = FeatureSchema.clamp(movePacketsThisTick, 0f, 10f);
        ring[base + FeatureSchema.F_HAS_LEVITATION] = hasLevitation ? 1f : 0f;
        ring[base + FeatureSchema.F_HAS_SLOW_FALLING] = hasSlowFalling ? 1f : 0f;
        ring[base + FeatureSchema.F_IN_SPECIAL_BLOCK] = inSpecialBlock ? 1f : 0f;
        ring[base + FeatureSchema.F_HURT_ACTIVE] = hurtActive ? 1f : 0f;
        ring[base + FeatureSchema.F_IS_USING_ITEM] = isUsingItem ? 1f : 0f;
        ring[base + FeatureSchema.F_USE_SPEED_MULT] = FeatureSchema.clamp(isUsingItem ? useSpeedMult : 1.0f, 0f, 1.0f);
        ring[base + FeatureSchema.F_EXPECTED_VEL_MAG] = FeatureSchema.clamp(expectedVelMag, 0f, 4.0f);

        // Advance kinematic state
        lastX = curX;
        lastY = curY;
        lastZ = curZ;
        lastDeltaY = dy;
        lastYaw = curYaw;
        lastPitch = curPitch;
        lastAngVel = angVel;
        lastAngAccel = angAccel;

        clearTickAccumulators();

        writeRow = (writeRow + 1) % FeatureSchema.WINDOW_SIZE;
        if (filledRows < FeatureSchema.WINDOW_SIZE) {
            filledRows++;
        }
        ticksSinceEval++;

        boolean suppressed = false;
        if (mlVelocitySuppressTicks > 0) {
            mlVelocitySuppressTicks--;
            suppressed = true;
        }
        if (mlFireworkSuppressTicks > 0) {
            mlFireworkSuppressTicks--;
            suppressed = true;
        }
        if (suppressed) {
            return false;
        }
        if (filledRows >= FeatureSchema.WINDOW_SIZE) {
            if (initialEvalOffset > 0) {
                initialEvalOffset--;
                return false;
            }
            if (ticksSinceEval >= Math.max(1, evalStride)) {
                ticksSinceEval = 0;
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true when ML inference is suppressed (e.g. during Mace/Spear launches)
     * but /mlac record is active and should still save the window for training/debugging.
     */
    public synchronized boolean shouldRecordSuppressedWindow(int evalStride) {
        if (recordLabel == null || !isMlSuppressed()) return false;
        if (filledRows >= FeatureSchema.WINDOW_SIZE) {
            if (initialEvalOffset > 0) {
                initialEvalOffset--;
                return false;
            }
            if (ticksSinceEval >= Math.max(1, evalStride)) {
                ticksSinceEval = 0;
                return true;
            }
        }
        return false;
    }

    public synchronized float getLastYaw() { return lastYaw; }
    public synchronized float getLastPitch() { return lastPitch; }
    public synchronized float getLastAngVel() { return lastAngVel; }

    private void clearTickAccumulators() {
        pendingHasPos = false;
        pendingHasRot = false;
        pendingHorizCollision = false;
        movePacketsThisTick = 0;
        packetIntervalAccumMs = 0f;
        packetIntervalSamples = 0;
        attackedThisTick = false;
        breakCompletedThisTick = false;
        pendingBreakRatio = 0f;
        placedThisTick = false;
        pendingPlaceAngleSnap = 0f;
        slotSwitchesThisTick = 0;
    }

    /**
     * Copies the chronological 64-tick window [oldest .. newest] into a fresh float[64 * 38].
     */
    public synchronized float[] copyWindow() {
        float[] out = new float[FeatureSchema.WINDOW_FLOATS];
        int nf = FeatureSchema.NUM_FEATURES;
        int ws = FeatureSchema.WINDOW_SIZE;
        for (int t = 0; t < ws; t++) {
            int row = (writeRow + t) % ws;
            System.arraycopy(ring, row * nf, out, t * nf, nf);
        }
        return out;
    }

    public java.util.UUID getPlayerId() { return playerId; }
    public String getPlayerName() { return playerName; }
    public void setPlayerName(String name) { this.playerName = name; }
    public WindowScorer getScorer() { return scorer; }
    public String getRecordLabel() { return recordLabel; }
    public String getRecordSessionId() { return recordSessionId; }
    public void setRecordLabel(String recordLabel) {
        this.recordLabel = recordLabel;
        this.recordSessionId = recordLabel != null ? java.util.UUID.randomUUID().toString() : null;
    }
    public synchronized int getFilledRows() { return filledRows; }
    public synchronized void grantGraceTicks(int ticks) {
        graceTicksRemaining = Math.max(graceTicksRemaining, ticks);
        physics.grantGrace(ticks);
    }

    /**
     * Marks a real velocity launch (Spear Lunge, Wind Burst, Wind Charge, TNT, End Crystal, Knockback).
     * Grants physics grace and suppresses ML window evaluation until the launch clears the 64-tick window.
     */
    public synchronized void onVelocityLaunch(int physicsGraceTicks, int mlSuppressTicks) {
        onVelocityLaunch(physicsGraceTicks, mlSuppressTicks, 0);
    }

    /**
     * Marks a major velocity launch with an optional capped airborne extension so long Wind Burst II/III
     * or Spear Lunge arcs keep both physics grace and ML suppression alive until landing + 1 full window.
     */
    public synchronized void onVelocityLaunch(int physicsGraceTicks, int mlSuppressTicks, int maxAirGraceTicks) {
        if (maxAirGraceTicks > 0) {
            physics.grantVelocityGrace(physicsGraceTicks, maxAirGraceTicks);
            mlAirborneSuppressCapTicks = Math.max(mlAirborneSuppressCapTicks, maxAirGraceTicks);
            leftGroundDuringLaunch = false;
        } else {
            physics.grantVelocityGrace(physicsGraceTicks);
        }
        mlVelocitySuppressTicks = Math.max(mlVelocitySuppressTicks, mlSuppressTicks);
        ticksSinceEval = 0;
    }

    /**
     * Feeds MC 26.4.1's authoritative impulse state ({@code isIgnoringFallDamageFromCurrentImpulse()}
     * / {@code isInPostImpulseGraceTime()}) and real server ground collision each tick so Wind Burst,
     * Wind Charge, Spear Lunge, and Mace smash combos never expire grace mid-air.
     */
    public synchronized void setServerImpulseActive(boolean active, boolean serverGround) {
        if (active && !serverGround) {
            mlVelocitySuppressTicks = Math.max(mlVelocitySuppressTicks, 70);
            mlAirborneSuppressCapTicks = Math.max(mlAirborneSuppressCapTicks, 120);
            ticksSinceEval = 0;
        }
        if (!serverGround) {
            if (mlAirborneSuppressCapTicks > 0) {
                leftGroundDuringLaunch = true;
                mlAirborneSuppressCapTicks--;
                mlVelocitySuppressTicks = Math.max(mlVelocitySuppressTicks, 70);
            }
        } else if (leftGroundDuringLaunch) {
            mlAirborneSuppressCapTicks = 0;
            leftGroundDuringLaunch = false;
        } else if (mlAirborneSuppressCapTicks > 0) {
            mlAirborneSuppressCapTicks = Math.max(0, mlAirborneSuppressCapTicks - 4);
        }
        physics.extendLaunchGraceWhileAirborne(serverGround, active && !serverGround);
    }

    public synchronized void markLungeSpearHeld(long nowMs) {
        lastLungeSpearMs = Math.max(lastLungeSpearMs, nowMs);
    }

    public synchronized boolean recentlyHeldLungeSpear(long nowMs, long windowMs) {
        return lastLungeSpearMs > 0L && (nowMs - lastLungeSpearMs) <= windowMs;
    }

    /**
     * Records a server-verified firework rocket boost during Elytra flight.
     * Grants ElytraFly physics grace and suppresses ML until the rocket burn + 64-tick window clear.
     * Hacked ElytraFly never consumes firework rockets, so detection remains unaffected.
     */
    public synchronized void onFireworkBoost(int boostTicks) {
        physics.grantFireworkBoost(boostTicks);
        mlFireworkSuppressTicks = Math.max(mlFireworkSuppressTicks, Math.min(160, boostTicks + 64));
        ticksSinceEval = 0;
    }

    public synchronized boolean isMlSuppressed() {
        return mlVelocitySuppressTicks > 0 || mlFireworkSuppressTicks > 0;
    }

    public RttTracker getRttTracker() {
        return rttTracker;
    }

    public float getEffectivePingMs(float keepAliveLatencyMs) {
        return rttTracker.effectivePingMs(keepAliveLatencyMs, System.nanoTime());
    }

    public NettySnapshot getNettySnapshot() {
        return nettySnapshot;
    }

    public void updateNettySnapshot(NettySnapshot snap) {
        this.nettySnapshot = snap;
    }
}
