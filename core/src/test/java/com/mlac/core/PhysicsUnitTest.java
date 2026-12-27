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

        // Even without any launch packet, a steep Mace dive (dy = -1.8 b/t) must tolerate 4.48b
        PhysicsState diver = new PhysicsState();
        diver.reset(0, 100, 0, 0);
        diver.tick(cfg, 0, 98.2, 0, false, false, false, false, false, false, false, false, false, -1, -1, false, 4f, 4f, t);
        assertNull(diver.checkReach(cfg, 4.48f, 4f, t + 100L, 3.0f));
        assertNotNull(diver.checkReach(cfg, 5.20f, 4f, t + 2_500L, 3.0f));

        // Flat ground normal combat must still enforce 4.10b strictly
        PhysicsState flat = new PhysicsState();
        flat.reset(0, 64, 0, 0);
        assertNotNull(flat.checkReach(cfg, 4.29f, 3f, t + 100L, 3.0f));
    }
}
