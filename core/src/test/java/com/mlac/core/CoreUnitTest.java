package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CoreUnitTest {

    @Test
    void ringBufferWrapsChronologically() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "Tester", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        boolean ready = false;
        for (int t = 1; t <= 120; t++) {
            st.onMovePacket(t * 0.2, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            ready = st.flushTick(t * 0.2, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 40f, 15f, 16);
        }
        assertTrue(ready || st.getFilledRows() == FeatureSchema.WINDOW_SIZE);
        float[] win = st.copyWindow();
        assertEquals(FeatureSchema.WINDOW_FLOATS, win.length);
        // Most recent row should have deltaX ~ 0.2 and pingMs = 40
        int lastRow = (FeatureSchema.WINDOW_SIZE - 1) * FeatureSchema.NUM_FEATURES;
        assertEquals(0.2f, win[lastRow + FeatureSchema.F_DELTA_X], 1e-3f);
        assertEquals(40f, win[lastRow + FeatureSchema.F_PING_MS], 1e-3f);
    }

    @Test
    void scorerSuppressesHighMsptAndSingleSpike() {
        ScoringConfig cfg = new ScoringConfig();
        WindowScorer scorer = new WindowScorer(cfg);

        // Single spike -> no alert
        var r1 = scorer.update(0.99f, 60f, 20f, 1000L);
        assertFalse(r1.shouldAlert());

        // High MSPT lag -> decays and never alerts
        for (int i = 0; i < 10; i++) {
            var r = scorer.update(0.99f, 60f, 120f, 2000L + i * 500L);
            assertFalse(r.shouldAlert());
        }
        assertEquals(0f, scorer.getBuffer(), 1e-4f);

        // Sustained high anomaly under healthy MSPT -> alerts reliably
        boolean alerted = false;
        for (int i = 0; i < 8; i++) {
            var r = scorer.update(0.98f, 45f, 15f, 10_000L + i * 1000L);
            if (r.shouldAlert()) alerted = true;
        }
        assertTrue(alerted);
    }

    @Test
    void gcdTrackerConvergesAndFlagsOffGridSnap() {
        GcdTracker gcd = new GcdTracker();
        float step = 0.15f; // realistic fixed sensitivity step
        for (int i = 0; i < 30; i++) {
            gcd.updateYaw(step * ((i % 4) + 1));
        }
        float onGridErr = gcd.updateYaw(step * 3);
        float offGridErr = gcd.updateYaw(step * 3.5f);
        assertTrue(onGridErr < 0.08f, "Expected low GCD error on-grid, got " + onGridErr);
        assertTrue(offGridErr > 0.25f, "Expected elevated GCD error off-grid, got " + offGridErr);

        // Verify full sensitivity range (including ultra-low 0.01-0.04 deg) stays clean on-grid
        // while still flagging off-grid snaps accurately
        for (float s : new float[]{0.01f, 0.02f, 0.04f, 0.08f, 0.15f, 0.30f, 0.80f, 1.20f}) {
            GcdTracker t = new GcdTracker();
            for (int i = 0; i < 40; i++) {
                t.updateYaw(s * ((i % 5) + 1));
            }
            float onErr = t.updateYaw(s * 3);
            float offErr = t.updateYaw(s * 3.5f);
            assertTrue(onErr < 0.08f, "On-grid GCD error too high for sens=" + s + ": " + onErr);
            assertTrue(offErr > 0.25f, "Off-grid GCD error too low for sens=" + s + ": " + offErr);
        }
    }

    @Test
    void velocityLaunchSuppressesMlSubmissionUntilWindowClears() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "Lunger", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        // Fill window with normal ticks
        for (int t = 1; t <= 64; t++) {
            st.onMovePacket(t * 0.2, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            st.flushTick(t * 0.2, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 5f, 5f, 10);
        }

        // Simulate Spear Lunge / Wind Charge / Explosion launch
        st.markLungeSpearHeld(1_000L);
        assertTrue(st.recentlyHeldLungeSpear(1_200L, 400L));
        assertFalse(st.recentlyHeldLungeSpear(2_000L, 400L));

        st.onVelocityLaunch(32, 70);
        assertTrue(st.isMlSuppressed());
        for (int t = 65; t < 135; t++) {
            st.onMovePacket(t * 0.9, 66, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            assertFalse(
                st.flushTick(t * 0.9, 66, 0, 0, 0, false, false, false, false, false, false, false, 1.0f, 0f, 5f, 5f, 10),
                "ML submission must stay suppressed during launch window at tick " + t
            );
        }
        assertFalse(st.isMlSuppressed());
    }

    @Test
    void airborneLaunchKeepsMlSuppressedUntilLandingPlusFullWindow() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "WindBurster", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        for (int t = 1; t <= 64; t++) {
            st.onMovePacket(t * 0.2, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            st.flushTick(t * 0.2, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 4f, 4f, 10);
        }

        // Launch starts on ground (2 ticks before liftoff), then stays airborne for 95 ticks (Wind Burst III)
        st.onVelocityLaunch(36, 70, 140);
        for (int t = 65; t <= 66; t++) {
            st.setServerImpulseActive(false, true);
            st.onMovePacket(t * 0.5, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            assertFalse(st.flushTick(t * 0.5, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 4f, 4f, 10));
        }

        for (int t = 67; t <= 161; t++) {
            boolean impulse = t < 110;
            st.setServerImpulseActive(impulse, false);
            st.onMovePacket(t * 0.8, 72, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            assertFalse(
                st.flushTick(t * 0.8, 72, 0, 0, 0, false, false, false, false, false, false, false, 1.0f, 0f, 4f, 4f, 10),
                "ML must stay suppressed during extended Wind Burst airtime at tick " + t
            );
        }

        // After landing (last airborne tick was 161, which already ticked suppress down to 69),
        // wait the remaining 69 clean ticks (exceeds WINDOW_SIZE=64) before ML resumes evaluating
        for (int t = 162; t <= 230; t++) {
            st.setServerImpulseActive(false, true);
            st.onMovePacket(t * 0.2, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            assertFalse(
                st.flushTick(t * 0.2, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 4f, 4f, 10),
                "ML must wait full post-landing window at tick " + t
            );
        }
        assertFalse(st.isMlSuppressed());

        // Normal post-landing ticks resume evaluation cleanly
        boolean resumed = false;
        for (int t = 231; t <= 245; t++) {
            st.setServerImpulseActive(false, true);
            st.onMovePacket(t * 0.2, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            if (st.flushTick(t * 0.2, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 4f, 4f, 10)) {
                resumed = true;
            }
        }
        assertTrue(resumed, "ML should resume evaluation cleanly after launch clears window");
    }

    @Test
    void fireworkBoostSuppressesMlUntilBurnAndWindowClear() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "Rocketeer", cfg);
        st.onTeleportOrReset(0, 120, 0, 0, 0, 0);

        for (int t = 1; t <= 64; t++) {
            st.onMovePacket(t * 1.2, 120, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            st.flushTick(t * 1.2, 120, 0, 0, 0, false, false, false, true, false, false, false, 1.0f, 0f, 3f, 4f, 10);
        }

        st.onFireworkBoost(65); // 65 + 64 = 129 suppressed ticks
        assertTrue(st.isMlSuppressed());
        for (int t = 65; t <= 193; t++) {
            st.onMovePacket(t * 1.5, 120, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            assertFalse(
                st.flushTick(t * 1.5, 120, 0, 0, 0, false, false, false, true, false, false, false, 1.0f, 0f, 3f, 4f, 10),
                "ML must remain suppressed during firework boost at tick " + t
            );
        }
        assertFalse(st.isMlSuppressed());
    }

    @Test
    void extendedContextFeaturesPopulateWindow() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "CtxPlayer", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        for (int t = 1; t <= 64; t++) {
            st.onMovePacket(t * 0.1, 64 + t * 0.05, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            boolean lev = (t == 64);
            boolean slowFall = (t == 63);
            boolean special = (t >= 62);
            boolean hurt = (t == 64);
            st.flushTick(
                t * 0.1, 64 + t * 0.05, 0, 0, 0, false,
                false, false, false, false, false, false,
                1.0f, 0f, 40f, 12f,
                lev, slowFall, special, hurt,
                16
            );
        }

        float[] win = st.copyWindow();
        assertEquals(64 * FeatureSchema.NUM_FEATURES, win.length);
        assertEquals(FeatureSchema.NUM_FEATURES, FeatureSchema.NAMES.length);
        assertEquals(41, FeatureSchema.NUM_FEATURES);
        int last = 63 * FeatureSchema.NUM_FEATURES;
        int prev = 62 * FeatureSchema.NUM_FEATURES;
        assertEquals(1.0f, win[last + FeatureSchema.F_HAS_LEVITATION], 1e-5f);
        assertEquals(0.0f, win[last + FeatureSchema.F_HAS_SLOW_FALLING], 1e-5f);
        assertEquals(1.0f, win[last + FeatureSchema.F_IN_SPECIAL_BLOCK], 1e-5f);
        assertEquals(1.0f, win[last + FeatureSchema.F_HURT_ACTIVE], 1e-5f);
        assertEquals(1.0f, win[prev + FeatureSchema.F_HAS_SLOW_FALLING], 1e-5f);
        assertEquals(0.0f, win[prev + FeatureSchema.F_HURT_ACTIVE], 1e-5f);
        assertEquals(0.0f, win[last + FeatureSchema.F_IS_USING_ITEM], 1e-5f);
        assertEquals(1.0f, win[last + FeatureSchema.F_USE_SPEED_MULT], 1e-5f);
        assertEquals(0.0f, win[last + FeatureSchema.F_EXPECTED_VEL_MAG], 1e-5f);
    }

    @Test
    void recordingStillCapturesWindowsDuringLaunchSuppression() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "SpearUser", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);
        st.setRecordLabel("cheat");

        for (int t = 1; t <= 85; t++) {
            st.onMovePacket(t * 0.3, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            st.flushTick(t * 0.3, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 10f, 8f, 10);
        }

        // Launch suppresses ML evaluation, but recording must still trigger on stride
        st.onVelocityLaunch(36, 70, 120);
        assertTrue(st.isMlSuppressed());
        boolean recordedWhileSuppressed = false;
        for (int t = 86; t <= 105; t++) {
            st.onMovePacket(t * 0.6, 68, 0, true, 0, 0, true, false, false, t * 50_000_000L);
            assertFalse(st.flushTick(t * 0.6, 68, 0, 0, 0, false, false, false, false, false, false, false, 1.0f, 0f, 10f, 8f, 10));
            if (st.shouldRecordSuppressedWindow(10)) {
                recordedWhileSuppressed = true;
            }
        }
        assertTrue(recordedWhileSuppressed, "Expected /mlac record to keep saving windows during suppressed Mace/Spear launches");
    }

    @Test
    void groundedServerImpulseDoesNotLockMlSuppressionForever() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "GroundedKb", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        for (int t = 1; t <= 64; t++) {
            st.onMovePacket(0, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            st.flushTick(0, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 10f, 5f, 10);
        }

        // Repeatedly staying on the ground with serverImpulse=true (e.g. cancelled KB) must NOT activate suppression
        for (int t = 65; t <= 100; t++) {
            st.setServerImpulseActive(true, true);
            assertFalse(st.isMlSuppressed(), "Grounded impulse must not lock ML suppression at tick " + t);
            st.onMovePacket(0, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
            st.flushTick(0, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, 10f, 5f, 10);
        }
    }
}
