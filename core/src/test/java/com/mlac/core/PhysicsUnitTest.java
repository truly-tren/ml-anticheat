package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PhysicsUnitTest {

    @Test
    void noFallSpoofFlagsAndEnforcesRealFallDamage() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 80, 0, 0);

        boolean flagged = false;
        double enforcedFall = 0.0;
        double y = 80.0;
        long t = 1000L;

        // Fall 10 blocks while spoofing clientOnGround=true
        for (int i = 0; i < 20; i++) {
            y -= 0.5;
            var act = ps.tick(cfg, 0, y, 0, true, false, false, false, false, false, false, false, false, -1, -1, false, 180f, 12f, t + i * 50L);
            if (act.alertDetail() != null && act.alertDetail().startsWith("NOFALL")) {
                flagged = true;
            }
        }
        assertTrue(flagged, "Expected NOFALL alert during spoofed airborne fall");

        // Land on real server ground
        var land = ps.tick(cfg, 0, y, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 180f, 12f, t + 1100L);
        enforcedFall = land.enforceFallDistance();
        assertTrue(enforcedFall >= 9.5, "Expected real fall damage enforced (>=9.5), got " + enforcedFall);
    }

    @Test
    void flyHoverFlagsAndSetsBackToSafeGround() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(5, 64, 5, 0);

        boolean flagged = false;
        boolean setback = false;
        double sbY = 0;
        long t = 1000L;

        // Jump up slightly and hover stationary mid-air for 30 ticks
        for (int i = 0; i < 30; i++) {
            double y = i < 4 ? 64 + (i + 1) * 0.4 : 65.6;
            var act = ps.tick(cfg, 5 + i * 0.1, y, 5, false, false, false, false, false, false, false, false, false, -1, -1, false, 175f, 10f, t + i * 50L);
            if (act.alertDetail() != null && act.alertDetail().startsWith("FLY")) {
                flagged = true;
            }
            if (act.setback()) {
                setback = true;
                sbY = act.setbackY();
            }
        }
        assertTrue(flagged, "Expected FLY alert during sustained mid-air hover");
        assertTrue(setback, "Expected setback for proven FLY hover");
        assertEquals(64.0, sbY, 1e-3);
    }

    @Test
    void legitJumpElytraWaterAndHighPingProduceZeroFlags() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 1000L;

        // Normal jump arc (11 ticks airborne)
        double[] ys = {64.42, 64.75, 65.0, 65.17, 65.25, 65.24, 65.15, 64.97, 64.70, 64.35, 64.0};
        for (int i = 0; i < ys.length; i++) {
            boolean ground = i == ys.length - 1;
            var act = ps.tick(cfg, i * 0.25, ys[i], 0, ground, ground, false, false, false, false, false, false, false, -1, -1, false, 200f, 18f, t + i * 50L);
            assertNull(act.alertDetail(), "Unexpected flag during normal jump: " + act.alertDetail());
            assertFalse(act.setback());
            assertEquals(0.0, act.enforceFallDistance());
        }

        // Sustained elytra flight at high speed
        for (int i = 0; i < 40; i++) {
            var act = ps.tick(cfg, 3.0 + i * 1.4, 90, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 220f, 20f, t + 1000L + i * 50L);
            assertNull(act.alertDetail());
            assertFalse(act.setback());
        }
    }

    @Test
    void reachAndFastBreakChecksWork() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        assertNull(ps.checkReach(cfg, 3.2f, 180f, 1000L));
        assertNotNull(ps.checkReach(cfg, 4.7f, 180f, 1000L));

        assertNull(ps.checkFastBreak(cfg, 1.0f, 1.0f, 1000L)); // instamine safe
        assertNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 1000L)); // 1st spike tolerated
        assertNotNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 1100L)); // 2nd consecutive flags
    }

    @Test
    void velocityGraceExemptsWindChargeAndTntLaunches() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        ps.grantVelocityGrace(28); // Wind Charge / TNT / Crystal launch

        double y = 64.0;
        for (int i = 0; i < 24; i++) {
            y += (i < 12 ? 0.55 : -0.15);
            var act = ps.tick(cfg, i * 1.1, y, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 180f, 12f, 1000L + i * 50L);
            assertNull(act.alertDetail(), "Unexpected flag during velocity launch: " + act.alertDetail());
            assertFalse(act.setback());
        }
    }

    @Test
    void reachRespectsSpearAttackRangeAndVelocityLaunchMargin() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();

        // Standard sword/mace still flags > 4.10
        assertNotNull(ps.checkReach(cfg, 4.15f, 2f, 1_000L, 3.0f));

        // Spear with AttackRange (e.g. 4.625) must NOT flag at 4.12 or 5.20
        assertNull(ps.checkReach(cfg, 4.12f, 2f, 5_000L, 4.625f));
        assertNull(ps.checkReach(cfg, 5.20f, 2f, 6_000L, 4.625f));
        assertNotNull(ps.checkReach(cfg, 6.20f, 2f, 7_000L, 4.625f));

        // During active Spear Lunge / Wind Charge launch, 4.12 with mace must NOT flag
        ps.grantVelocityGrace(30);
        assertNull(ps.checkReach(cfg, 4.12f, 2f, 12_000L, 3.0f));
        assertNotNull(ps.checkReach(cfg, 5.10f, 2f, 13_000L, 3.0f));
    }

    @Test
    void windBurstAirborneLaunchAndSteepMaceDivePreventReachAndFlyFalseFlags() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        ps.grantVelocityGrace(36, 140);

        double y = 64.0;
        long t = 1_000L;

        // 2 ticks on ground before liftoff must NOT clear launch grace
        for (int i = 0; i < 2; i++) {
            ps.extendLaunchGraceWhileAirborne(true, false);
            assertNull(ps.tick(cfg, i * 0.3, y, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 4f, 4f, t + i * 50L).alertDetail());
        }

        // 90 ticks airborne (Wind Burst II/III arc: ascent, apex, fast dive)
        for (int i = 2; i < 92; i++) {
            double dy = i < 40 ? 0.55 : -0.95;
            y = Math.max(64.5, y + dy);
            boolean serverImpulse = i < 25;
            ps.extendLaunchGraceWhileAirborne(false, serverImpulse);
            var act = ps.tick(cfg, i * 0.65, y, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 4f, 4f, t + i * 50L);
            assertNull(act.alertDetail(), "Unexpected physics flag during Wind Burst flight at tick " + i + ": " + act.alertDetail());
            assertFalse(act.setback());
        }

        // Spear Mace hits at 4.48b and 4.29b during late Wind Burst dive must NOT false-flag
        assertNull(ps.checkReach(cfg, 4.48f, 4f, t + 5_000L, 3.0f));
        assertNull(ps.checkReach(cfg, 4.29f, 3f, t + 8_000L, 3.0f));

        // Even without any launch packet, a steep Mace dive (dy = -1.8 b/t) must tolerate 5.01b
        PhysicsState diver = new PhysicsState();
        diver.reset(0, 100, 0, 0);
        diver.tick(cfg, 0, 98.2, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 4f, 4f, t);
        assertNull(diver.checkReach(cfg, 4.48f, 4f, t + 100L, 3.0f));
        assertNull(diver.checkReach(cfg, 5.01f, 3f, t + 200L, 3.0f));
        assertNotNull(diver.checkReach(cfg, 5.60f, 4f, t + 2_500L, 3.0f));

        // Flat ground normal combat must still enforce 4.10b strictly
        PhysicsState flat = new PhysicsState();
        flat.reset(0, 64, 0, 0);
        assertNotNull(flat.checkReach(cfg, 4.29f, 3f, t + 100L, 3.0f));
    }

    @Test
    void elytraFlyDetectsHoverAndLockedClimbWhileExemptingFireworksAndVanillaGlide() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 120, 0, 0);
        long t = 1_000L;

        // 1. Meteor-style dead-flat Elytra hover (dy = 0.0) must flag
        boolean flaggedHover = false;
        for (int i = 0; i < 20; i++) {
            ps.tick(cfg, i * 1.0, 120.0, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 8f, 5f, t + i * 50L);
            String alert = ps.checkElytraFly(cfg, true, false, false, false, false, false, false, false, 5f, t + i * 50L);
            if (alert != null && alert.contains("elytra-hover")) flaggedHover = true;
        }
        assertTrue(flaggedHover, "Expected FLY (elytra-hover) on sustained flat Elytra hover");

        // 2. Firework boost exempts constant/flat Elytra flight cleanly
        PhysicsState fw = new PhysicsState();
        fw.reset(0, 120, 0, 0);
        fw.grantFireworkBoost(80);
        for (int i = 0; i < 30; i++) {
            fw.tick(cfg, i * 1.5, 120.0 + i * 0.5, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 8f, 5f, t + i * 50L);
            assertNull(fw.checkElytraFly(cfg, true, false, false, false, false, false, false, false, 5f, t + i * 50L));
        }

        // 3. Normal vanilla Elytra glide with gravity drift produces zero flags
        PhysicsState glide = new PhysicsState();
        glide.reset(0, 150, 0, 0);
        double gy = 150.0;
        double gdy = -0.10;
        for (int i = 0; i < 30; i++) {
            gdy -= 0.04;
            gy += gdy;
            glide.tick(cfg, i * 1.2, gy, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 8f, 5f, t + i * 50L);
            assertNull(glide.checkElytraFly(cfg, true, false, false, false, false, false, false, false, 5f, t + i * 50L));
        }

        // 4. Constant locked zero-accel climb without firework boost must flag
        PhysicsState climb = new PhysicsState();
        climb.reset(0, 100, 0, 0);
        boolean flaggedClimb = false;
        for (int i = 0; i < 24; i++) {
            climb.tick(cfg, i * 0.9, 100.0 + i * 0.35, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 8f, 5f, t + i * 50L);
            String alert = climb.checkElytraFly(cfg, true, false, false, false, false, false, false, false, 5f, t + i * 50L);
            if (alert != null && alert.contains("elytra-climb")) flaggedClimb = true;
        }
        assertTrue(flaggedClimb, "Expected FLY (elytra-climb) on sustained locked Elytra climb");
    }

    @Test
    void elytraToMacePullUpDoesNotFalseSetbackAndRealAscendStillFlags() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 1_000L;

        // Gliding, then swap Elytra -> Chestplate while coasting upward and decelerating under gravity
        double y = 80.0;
        for (int i = 0; i < 6; i++) {
            y += 0.5;
            ps.tick(cfg, i * 1.2, y, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 3f, 5f, t + i * 50L);
        }
        double dy = 0.65;
        for (int i = 6; i < 30; i++) {
            y += dy;
            var act = ps.tick(cfg, i * 0.5, y, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 3f, 5f, t + i * 50L);
            assertNull(act.alertDetail(), "Unexpected flag during Elytra->Mace deceleration arc at tick " + i + ": " + act.alertDetail());
            assertFalse(act.setback());
            dy -= 0.08;
        }

        // Sustained gravity-defying Fly ascend (constant dy = +0.25) must still flag and set back
        PhysicsState hacker = new PhysicsState();
        hacker.reset(0, 64, 0, 0);
        boolean flagged = false;
        boolean setback = false;
        for (int i = 0; i < 25; i++) {
            var act = hacker.tick(cfg, 0, 64.0 + i * 0.25, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 5f, 5f, t + i * 50L);
            if (act.alertDetail() != null && act.alertDetail().startsWith("FLY (ascend")) flagged = true;
            if (act.setback()) setback = true;
        }
        assertTrue(flagged, "Expected FLY (ascend) on sustained gravity-defying upward flight");
        assertTrue(setback, "Expected setback on proven FLY (ascend)");
    }

    @Test
    void hitboxCheckCatchesExpandedHitboxesWithoutFlaggingLegitOrSpearHits() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 20_000L;

        // Ray directly hitting a box in front (south, yaw=0) returns 0.0
        assertEquals(0f, TargetMath.rayDistanceToBox(0, 65.62, 0, 0f, 0f, 6.0, -0.3, 64.0, 2.7, 0.3, 65.8, 3.3), 1e-4f);
        // Ray pointing 25 deg off target at 3.0m misses by ~0.97m outside 0.3m half-width
        float miss = TargetMath.rayDistanceToBox(0, 65.62, 0, 25f, 0f, 6.0, -0.3, 64.0, 2.7, 0.3, 65.8, 3.3);
        assertTrue(miss > 0.85f, "Expected significant miss distance, got " + miss);

        // 1. Direct legit hits never flag
        for (int i = 0; i < 6; i++) {
            assertNull(ps.checkHitbox(cfg, 0.0f, 3.0f, 0f, 5f, 30f, 10f, t + i * 600L));
        }
        // 2. Close-range body flick (< 1.85m) never flags
        for (int i = 0; i < 6; i++) {
            assertNull(ps.checkHitbox(cfg, 0.9f, 1.5f, 0f, 30f, 30f, 10f, t + 4_000L + i * 500L));
        }
        // 3. Spear hitbox margin (+0.5) protects slightly off-center legit Spear hits
        for (int i = 0; i < 4; i++) {
            assertNull(ps.checkHitbox(cfg, 1.0f, 3.5f, 0.5f, 10f, 30f, 10f, t + 8_000L + i * 500L));
        }
        // 4. Repeated blatant Hitboxes misses (1.2m off real box) flag even during Mace/Spear launch grace
        ps.grantVelocityGrace(40, 100);
        String alert = null;
        for (int i = 0; i < 3; i++) {
            String res = ps.checkHitbox(cfg, 1.2f, 3.2f, 0f, 5f, 20f, 8f, t + 12_000L + i * 600L);
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.startsWith("HITBOX ("));
    }

    @Test
    void noSlowCatchesFullSpeedItemUseWhileIgnoringMomentumCarryoverAndSlowWalk() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 50_000L;

        // First 5 ticks of momentum carryover after starting to eat must NOT flag
        for (int i = 1; i <= 5; i++) {
            ps.tick(cfg, i * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(ps.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L));
        }
        // Legitimate slowed ground movement while eating (~0.08 b/t) must NOT flag
        for (int i = 6; i <= 20; i++) {
            ps.tick(cfg, 1.4 + (i - 5) * 0.08, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(ps.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L));
        }
        // Sustained full sprint speed (0.28 b/t) while using item past tick 6 MUST flag
        PhysicsState hacker = new PhysicsState();
        hacker.reset(0, 64, 0, 0);
        String alert = null;
        for (int i = 1; i <= 18; i++) {
            hacker.tick(cfg, i * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            String res = hacker.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L);
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.startsWith("NOSLOW ("));
    }

    @Test
    void noSlowExemptsSpearAndFullSpeedUseEffectsWhileKeepingSlowItemChecksStrict() {
        PhysicsConfig cfg = new PhysicsConfig();
        long t = 60_000L;

        // 1. Spear (MC 26.4.1 UseEffects: canSprint=true, speedMultiplier=1.0f) held at full sprint speed must NEVER flag
        PhysicsState spearUser = new PhysicsState();
        spearUser.reset(0, 64, 0, 0);
        for (int i = 1; i <= 40; i++) {
            spearUser.tick(cfg, i * 0.30, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(spearUser.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L, 1.0f, true),
                "Spear hold at full speed must not false-flag NoSlow at tick " + i);
        }

        // 2. Even if canSprint=false, speedMultiplier=1.0f (no vanilla slowdown) must NOT flag
        PhysicsState noSlowItem = new PhysicsState();
        noSlowItem.reset(0, 64, 0, 0);
        for (int i = 1; i <= 30; i++) {
            noSlowItem.tick(cfg, i * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(noSlowItem.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L, 1.0f, false));
        }

        // 3. Intermediate custom item (speedMultiplier=0.6f, canSprint=false) allows 0.25 b/t without flagging
        PhysicsState midItem = new PhysicsState();
        midItem.reset(0, 64, 0, 0);
        for (int i = 1; i <= 25; i++) {
            midItem.tick(cfg, i * 0.25, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(midItem.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L, 0.6f, false));
        }

        // 4. Switching from eating (building streak) to holding a spear must reset streak cleanly
        PhysicsState switcher = new PhysicsState();
        switcher.reset(0, 64, 0, 0);
        for (int i = 1; i <= 12; i++) {
            switcher.tick(cfg, i * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            assertNull(switcher.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L, 0.2f, false));
        }
        // Hold spear for 1 tick -> streak resets to 0
        switcher.tick(cfg, 13 * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + 13 * 50L);
        assertNull(switcher.checkNoSlow(cfg, true, 13, true, false, false, false, -1, 20f, 8f, t + 13 * 50L, 1.0f, true));

        // 5. Normal food/shield (speedMultiplier=0.2f, canSprint=false) at full sprint speed still flags
        PhysicsState hacker = new PhysicsState();
        hacker.reset(0, 64, 0, 0);
        String alert = null;
        for (int i = 1; i <= 18; i++) {
            hacker.tick(cfg, i * 0.28, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 50L);
            String res = hacker.checkNoSlow(cfg, true, i, true, false, false, false, -1, 20f, 8f, t + i * 50L, 0.2f, false);
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.startsWith("NOSLOW ("));
    }

    @Test
    void velocityCheckCatchesBlatantAntiKbAndExemptsLegitAndObstacles() {
        PhysicsConfig cfg = new PhysicsConfig();
        long t = 100_000L;

        // 1. Blatant 0% KB on 3 consecutive hits flags VELOCITY
        PhysicsState hacker = new PhysicsState();
        hacker.reset(0, 64, 0, 0);
        String alert = null;
        for (int hit = 0; hit < 3; hit++) {
            hacker.recordExpectedVelocity(cfg, 0.35, 0.38, 0.0, 20f);
            for (int tick = 0; tick < 12; tick++) {
                String res = hacker.checkVelocity(
                    cfg, 0, 64, 0,
                    false, false, false, false, false, false, false, false, false, false, false,
                    20f, 8f, t + hit * 1000L + tick * 50L
                );
                if (res != null) alert = res;
            }
        }
        assertNotNull(alert, "Expected VELOCITY alert after 3 blatant ignored knockback hits");
        assertTrue(alert.startsWith("VELOCITY ("));

        // 2. Legit 100% KB (or reduced 50% KB) never flags
        PhysicsState legit = new PhysicsState();
        legit.reset(0, 64, 0, 0);
        for (int hit = 0; hit < 5; hit++) {
            legit.recordExpectedVelocity(cfg, 0.35, 0.38, 0.0, 60f);
            for (int tick = 0; tick < 12; tick++) {
                double dx = Math.min(0.25, tick * 0.08);
                double dy = tick == 1 ? 0.22 : (tick == 2 ? 0.30 : 0.0);
                assertNull(legit.checkVelocity(
                    cfg, dx, 64.0 + dy, 0,
                    false, false, false, false, false, false, false, false, false, false, false,
                    60f, 8f, t + hit * 1000L + tick * 50L
                ));
            }
        }

        // 3. Ceiling-blocked, shield-blocking, special block (cobweb), high ping (>350ms), and server lag never flag
        PhysicsState exempt = new PhysicsState();
        exempt.reset(0, 64, 0, 0);
        boolean[][] flags = {
            // ceiling, wall, liquid, special, blocking, highPing, highMspt
            {true, false, false, false, false, false, false},
            {false, false, true, false, false, false, false},
            {false, false, false, true, false, false, false},
            {false, false, false, false, true, false, false},
            {false, false, false, false, false, true, false},
            {false, false, false, false, false, false, true},
        };
        for (int i = 0; i < flags.length; i++) {
            boolean[] f = flags[i];
            exempt.recordExpectedVelocity(cfg, 0.0, 0.40, 0.0, f[5] ? 400f : 20f);
            for (int tick = 0; tick < 14; tick++) {
                assertNull(exempt.checkVelocity(
                    cfg, 0, 64, 0,
                    f[0], f[1], f[2], false, false, false, false, false, false, f[3], f[4],
                    f[5] ? 400f : 20f, f[6] ? 90f : 8f, t + i * 1000L + tick * 50L
                ));
            }
        }

        // 4. Blatant horizontal-only blast cancellation (>=0.50 b/t -> <=0.05b in open air) flags after 3 blasts
        PhysicsState hHack = new PhysicsState();
        hHack.reset(0, 64, 0, 0);
        String hAlert = null;
        boolean sawViolated = false;
        double rx = 0, ry = 0, rz = 0;
        for (int hit = 0; hit < 4; hit++) {
            hHack.recordExpectedVelocity(cfg, 0.65, 0.0, 0.0, 20f);
            boolean hitViolated = false;
            for (int tick = 0; tick < 12; tick++) {
                String res = hHack.checkVelocity(
                    cfg, 0.01, 64, 0,
                    false, false, false, false, false, false, false, false, false, false, false,
                    20f, 8f, t + hit * 1000L + tick * 50L
                );
                if (hHack.wasLastVelocityViolated()) {
                    hitViolated = true;
                    sawViolated = true;
                    rx = hHack.getLastVelReapplyX();
                    ry = hHack.getLastVelReapplyY();
                    rz = hHack.getLastVelReapplyZ();
                }
                if (res != null) hAlert = res;
            }
            if (hit < 2) {
                assertFalse(hitViolated, "Must NOT re-apply KB push before velocityStreak threshold (hit " + (hit + 1) + ")");
            } else {
                assertTrue(hitViolated, "Must re-apply KB push at and after velocityStreak threshold (hit " + (hit + 1) + ")");
            }
        }
        assertNotNull(hAlert, "Expected VELOCITY alert on 3 ignored horizontal blasts");
        assertTrue(hAlert.startsWith("VELOCITY ("));
        assertTrue(sawViolated, "Expected velocity violation flag for active KB reapply");
        assertEquals(0.65, rx, 1e-6);
        assertEquals(0.0, ry, 1e-6);
        assertEquals(0.0, rz, 1e-6);

        // One-shot skip guard prevents infinite loop when re-applying ClientboundSetEntityMotionPacket
        hHack.markSkipNextExpectedVelocity(t + 5_000L);
        assertTrue(hHack.consumeSkipExpectedVelocity(t + 5_100L));
        assertFalse(hHack.consumeSkipExpectedVelocity(t + 5_200L));
    }

    @Test
    void violationCancellationStaysActiveDuringAlertCooldownAndCoversTimerAndElytra() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 200_000L;

        // 1. Reach violation cancels immediately AND continues cancelling during 2s alert cooldown
        assertNotNull(ps.checkReach(cfg, 5.5f, 20f, 8f, t, 3.0f));
        assertTrue(ps.wasLastReachViolated());
        assertNull(ps.checkReach(cfg, 5.5f, 20f, 8f, t + 100L, 3.0f));
        assertTrue(ps.wasLastReachViolated(), "Repeated reach hit during alert cooldown must still cancel");
        assertNull(ps.checkReach(cfg, 2.5f, 20f, 8f, t + 200L, 3.0f));
        assertFalse(ps.wasLastReachViolated());

        // 2. Hitbox violation keeps cancelling subsequent bad rays during alert cooldown
        for (int i = 0; i < 3; i++) {
            ps.checkHitbox(cfg, 1.5f, 3.2f, 0f, 5f, 20f, 8f, t + i * 200L);
        }
        assertTrue(ps.wasLastHitboxViolated());
        assertNull(ps.checkHitbox(cfg, 1.5f, 3.2f, 0f, 5f, 20f, 8f, t + 800L));
        assertTrue(ps.wasLastHitboxViolated(), "Bad-ray hit during cooldown must still cancel");
        assertNull(ps.checkHitbox(cfg, 0.0f, 3.0f, 0f, 5f, 20f, 8f, t + 900L));
        assertFalse(ps.wasLastHitboxViolated());

        // 3. FastBreak keeps cancelling impossible breaks during alert cooldown
        ps.checkFastBreak(cfg, 2.0f, 18.0f, 20f, 8f, t);
        assertNotNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 20f, 8f, t + 100L));
        assertTrue(ps.wasLastFastBreakViolated());
        assertNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 20f, 8f, t + 200L));
        assertTrue(ps.wasLastFastBreakViolated(), "Impossible break during cooldown must still cancel");
        assertNull(ps.checkFastBreak(cfg, 18.0f, 18.0f, 20f, 8f, t + 300L));
        assertFalse(ps.wasLastFastBreakViolated());

        // 4. Timer burst triggers setback when cancelViolations=true, alerts-only when false
        PhysicsState timerHack = new PhysicsState();
        timerHack.reset(0, 64, 0, 0);
        boolean timerSetback = false;
        for (int i = 0; i < 45; i++) {
            timerHack.recordMovePacketTime(t + i * 30L); // ~33.3 pkt/s
            var act = timerHack.tick(cfg, 0, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 30L);
            if (act.setback()) timerSetback = true;
        }
        assertTrue(timerSetback, "Expected Timer burst to trigger safe setback when cancelViolations=true");

        PhysicsConfig alertOnly = new PhysicsConfig();
        alertOnly.cancelViolations = false;
        PhysicsState timerAlertOnly = new PhysicsState();
        timerAlertOnly.reset(0, 64, 0, 0);
        boolean alertSeen = false;
        for (int i = 0; i < 45; i++) {
            timerAlertOnly.recordMovePacketTime(t + i * 30L);
            var act = timerAlertOnly.tick(alertOnly, 0, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 8f, t + i * 30L);
            assertFalse(act.setback(), "Must not set back when cancelViolations=false");
            if (act.alertDetail() != null && act.alertDetail().startsWith("TIMER")) alertSeen = true;
        }
        assertTrue(alertSeen);

        // 5. consumeCancelAttack / consumeCancelBreak match exact entity/coords only once
        ps.markCancelAttack(42, t);
        assertFalse(ps.consumeCancelAttack(99, t + 10L));
        assertTrue(ps.consumeCancelAttack(42, t + 10L));
        assertFalse(ps.consumeCancelAttack(42, t + 20L));

        ps.markCancelBreak(10, 64, -20, t);
        assertFalse(ps.consumeCancelBreak(11, 64, -20, t + 10L));
        assertTrue(ps.consumeCancelBreak(10, 64, -20, t + 10L));
        assertFalse(ps.consumeCancelBreak(10, 64, -20, t + 20L));
    }
}
