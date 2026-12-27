package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NetworkJitterUnitTest {

    @Test
    void fluctuatingPingAndLegitMovementProduceZeroPhysicsFlags() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);

        Random rng = new Random(1337L);
        double x = 0.0;
        long nowMs = 1_000L;
        int jumpPhase = -1;
        double y = 64.0;

        for (int t = 0; t < 300; t++) {
            // Ping oscillates realistically between 35ms and 340ms with occasional spikes
            float ping = 45f + (float) (Math.sin(t / 11.0) * 65.0 + 75.0) + rng.nextFloat() * 45f;
            if (t % 37 == 0) {
                ping += 140f; // transient latency spike
            }
            float mspt = 10f + rng.nextFloat() * 22f;

            // Normal sprint-jump kinematics (~0.24-0.31 b/t)
            double speed = 0.25 + rng.nextDouble() * 0.05;
            x += speed;
            boolean serverGround;
            if (jumpPhase < 0 && t % 28 == 5) {
                jumpPhase = 0;
            }
            if (jumpPhase >= 0) {
                double dy = 0.42 - 0.08 * jumpPhase;
                y += dy;
                jumpPhase++;
                if (y <= 64.0) {
                    y = 64.0;
                    jumpPhase = -1;
                    serverGround = true;
                } else {
                    serverGround = false;
                }
            } else {
                y = 64.0;
                serverGround = true;
            }

            // Realistic jitter on packet delivery interval (average ~50ms = 20 pkt/s)
            long dtMs = 50L + (long) (rng.nextGaussian() * 14.0);
            dtMs = Math.max(15L, Math.min(130L, dtMs));
            nowMs += dtMs;
            ps.recordMovePacketTime(nowMs);

            var act = ps.tick(
                cfg, x, y, 0.0, serverGround, serverGround,
                false, false, false, false, false, false, false,
                -1, -1, false, ping, mspt, nowMs
            );
            assertNull(act.alertDetail(), "Unexpected flag at tick " + t + " (ping=" + ping + "ms): " + act.alertDetail());
            assertFalse(act.setback(), "Unexpected setback at tick " + t + " (ping=" + ping + "ms)");
            assertEquals(0.0, act.enforceFallDistance(), 1e-6);
        }
    }

    @Test
    void timerHandlesJitteryStallCatchupAndStillFlagsSustainedTimerHack() {
        PhysicsConfig cfg = new PhysicsConfig();

        // 1. Legit player with recurring TCP stalls (200ms) followed by 4 catch-up packets (2ms apart)
        //    Average rate stays 20 pkt/s -> must NOT trigger TIMER even with ping < 350ms
        PhysicsState legit = new PhysicsState();
        legit.reset(0, 64, 0, 0);
        Random rng = new Random(42L);
        long nowMs = 10_000L;
        double x = 0.0;
        for (int i = 0; i < 160; i++) {
            int burstPos = i % 4;
            long dtMs = burstPos == 0 ? 194L : 2L; // 194 + 2 + 2 + 2 = 200ms for 4 packets (20 pkt/s)
            nowMs += dtMs;
            float ping = 110f + rng.nextFloat() * 150f;
            x += 0.24;
            legit.recordMovePacketTime(nowMs);
            var act = legit.tick(
                cfg, x, 64.0, 0.0, true, true,
                false, false, false, false, false, false, false,
                -1, -1, false, ping, 16f, nowMs
            );
            assertNull(act.alertDetail(), "Legit stall+catchup wrongly flagged at packet " + i + ": " + act.alertDetail());
        }

        // 2. Real Timer hack (1.5x = 30 pkt/s, ~33ms +/- 4ms) under varying ping 40-180ms MUST still flag
        PhysicsState hacker = new PhysicsState();
        hacker.reset(0, 64, 0, 0);
        nowMs = 20_000L;
        x = 0.0;
        String timerAlert = null;
        for (int i = 0; i < 80; i++) {
            long dtMs = 33L + (long) Math.round(Math.sin(i) * 3.0);
            nowMs += dtMs;
            float ping = 40f + (i % 7) * 20f;
            x += 0.24;
            hacker.recordMovePacketTime(nowMs);
            var act = hacker.tick(
                cfg, x, 64.0, 0.0, true, true,
                false, false, false, false, false, false, false,
                -1, -1, false, ping, 14f, nowMs
            );
            if (act.alertDetail() != null && act.alertDetail().startsWith("TIMER")) {
                timerAlert = act.alertDetail();
            }
        }
        assertNotNull(timerAlert, "Expected TIMER alert on sustained 1.5x packet rate under varying ping");
    }

    @Test
    void reachHitboxAndNoSlowRespectOscillatingPingThresholds() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        long t = 50_000L;

        // Ping oscillating across 120 / 150 / 180 / 200ms thresholds
        // Legit high-ping reach (4.35b at 240ms) must NOT flag
        assertNull(ps.checkReach(cfg, 4.35f, 240f, t, 3.0f));
        // Blatant reach (4.70b at 240ms) still flags
        assertNotNull(ps.checkReach(cfg, 4.70f, 240f, t + 100L, 3.0f));

        // Hitbox check: slightly off-center (1.05b) at high ping (250ms, tol=0.55+0.55=1.10) must NOT flag
        for (int i = 0; i < 5; i++) {
            assertNull(ps.checkHitbox(cfg, 1.05f, 3.0f, 0f, 10f, 250f, 12f, t + 5_000L + i * 500L));
        }
        // Blatant expanded hitbox (1.60b miss) under moderate jittering ping (60-140ms) MUST flag
        float[] modPings = {60f, 110f, 140f, 80f};
        String hitboxAlert = null;
        for (int i = 0; i < modPings.length; i++) {
            String res = ps.checkHitbox(cfg, 1.60f, 3.0f, 0f, 5f, modPings[i], 12f, t + 10_000L + i * 600L);
            if (res != null) hitboxAlert = res;
        }
        assertNotNull(hitboxAlert, "Expected HITBOX alert under moderate jittering ping");

        // NoSlow check: borderline 0.21 b/t while eating at 190ms ping (maxUseSpeed=0.23) must NOT flag
        PhysicsState eater = new PhysicsState();
        eater.reset(0, 64, 0, 0);
        for (int i = 1; i <= 20; i++) {
            float ping = (i % 2 == 0) ? 190f : 220f;
            eater.tick(cfg, i * 0.21, 64.0, 0.0, true, true, false, false, false, false, false, false, false, -1, -1, false, ping, 12f, t + i * 50L);
            assertNull(eater.checkNoSlow(cfg, true, i, true, false, false, false, -1, ping, 12f, t + i * 50L));
        }
    }

    @Test
    void windowScorerScalesAndSuppressesPunishDuringHighPingSpikes() {
        ScoringConfig cfg = new ScoringConfig();
        WindowScorer scorer = new WindowScorer(cfg);

        // 1. Borderline score (0.92) at > 350ms ping scales to 0.828 (< alertWindowProb 0.85) -> never alerts/punishes
        for (int i = 0; i < 8; i++) {
            var res = scorer.update(0.92f, 380f, 15f, 1_000L + i * 500L);
            assertFalse(res.shouldAlert(), "Borderline high-ping score should not alert");
            assertFalse(res.shouldPunish(), "Borderline high-ping score should not punish");
        }

        // 2. Even extreme 0.99 score must NEVER trigger shouldPunish while ping > highPingMs (350ms)
        scorer.reset();
        boolean alertedHighPing = false;
        for (int i = 0; i < 10; i++) {
            var res = scorer.update(0.99f, 390f, 15f, 10_000L + i * 500L);
            if (res.shouldAlert()) alertedHighPing = true;
            assertFalse(res.shouldPunish(), "shouldPunish must be suppressed while ping > 350ms");
        }
        assertTrue(alertedHighPing, "Sustained 0.99 * 0.90 = 0.891 should still emit alert");

        // 3. Once ping drops back to normal (80ms) on sustained 0.99 anomalies, punish triggers cleanly
        boolean punishedNormalPing = false;
        for (int i = 0; i < 6; i++) {
            var res = scorer.update(0.99f, 80f, 15f, 20_000L + i * 500L);
            if (res.shouldPunish()) punishedNormalPing = true;
        }
        assertTrue(punishedNormalPing, "Expected shouldPunish once ping stabilizes below 350ms");
    }

    @Test
    void autoBanEngineEscalatesHighPingAndGatesExtremeLagAndNaN(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        long t = 100_000L;

        // 1. Extreme lag (> hardMaxPingMs 600ms) and NaN are still strictly suppressed
        UUID extreme = UUID.randomUUID();
        float[] extremePings = {601f, Float.NaN, 850f, 1200f};
        for (int i = 0; i < extremePings.length; i++) {
            assertNull(engine.recordSignal(extreme, "ExtremeLag", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "spike " + i, extremePings[i], 14f, 40, t + i * 10_000L));
        }
        assertTrue(bans.isEmpty());
        assertEquals(extremePings.length, engine.status(t + 40_000L).totalSuppressedBySafety());

        // 2. Holding 260ms ping (in (250, 600]): harder, NOT impossible (4 cooldown-separated honeypot hits)
        UUID holder = UUID.randomUUID();
        // First hit counts as half-weight (0.5/2)
        assertNull(engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "h1", 260f, 14f, 40, t));
        // Burst hits inside 5s cooldown must be ignored
        assertNull(engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "burst", 260f, 14f, 40, t + 1_000L));
        assertNull(engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "burst2", 260f, 14f, 40, t + 2_000L));
        // Hits 2 and 3 (cooldown-separated) still do not ban (1.0/2, 1.5/2)
        assertNull(engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "h2", 260f, 14f, 40, t + 6_000L));
        assertNull(engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "h3", 260f, 14f, 40, t + 12_000L));
        // Hit 4 at 260ms completes 2.0/2 -> banned
        AutoBanEngine.BanDecision hpBan = engine.recordSignal(holder, "Spoofer260", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "h4", 260f, 14f, 40, t + 18_000L);
        assertNotNull(hpBan, "Sustained cheating at 260ms ping must still be bannable after 2x evidence");
        assertEquals("TIER1_HONEYPOT_ESP", hpBan.tier());

        // 3. Holding 260ms on physics (default config): 8 events * 12pts = 96 < 100 (vs 4 events at normal ping)
        UUID physHolder = UUID.randomUUID();
        long pt = 200_000L;
        for (int i = 0; i < 8; i++) {
            assertNull(engine.recordSignal(physHolder, "Fly260", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 260f, 14f, 40, pt + i * 9_000L));
        }
        // Too-soon 9th event (only 4s after 8th, inside 8s high-ping cooldown) must not fire
        assertNull(engine.recordSignal(physHolder, "Fly260", AutoBanEngine.SignalType.PHYSICS, "fly-early", 260f, 14f, 40, pt + 7 * 9_000L + 4_000L));
        // Proper cooldown-separated 9th event reaches 108/100 -> bans via TIER2_CONSENSUS
        AutoBanEngine.BanDecision physBan = engine.recordSignal(physHolder, "Fly260", AutoBanEngine.SignalType.PHYSICS, "fly-9", 260f, 14f, 40, pt + 8 * 9_000L);
        assertNotNull(physBan, "Sustained physics cheating at 260ms must ban after 9 cooldown-separated violations (108/100)");
        assertEquals("TIER2_CONSENSUS", physBan.tier());

        // 4. Single high-ping fluke + 1 normal hit does NOT ban (0.5 + 1.0 = 1.5 < 2.0)
        UUID mixed = UUID.randomUUID();
        assertNull(engine.recordSignal(mixed, "Mixed", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "spike", 320f, 14f, 40, t + 50_000L));
        assertNull(engine.recordSignal(mixed, "Mixed", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ok 1", 40f, 14f, 40, t + 60_000L));
        assertNotNull(engine.recordSignal(mixed, "Mixed", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ok 2", 40f, 14f, 40, t + 70_000L));
        assertEquals(3, bans.size());
    }

    @Test
    void telemetryWindowCapturesBurstyPacketCadenceAndFluctuatingPing() {
        ScoringConfig cfg = new ScoringConfig();
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "Bursty", cfg);
        st.onTeleportOrReset(0, 64, 0, 0, 0, 0);

        long nowNs = 1_000_000_000L;
        double x = 0.0;
        for (int t = 1; t <= 64; t++) {
            float ping = 60f + (t % 5) * 45f; // fluctuates 60..240ms
            if (t == 62) {
                // Stall tick: 0 move packets arrive
            } else if (t == 63) {
                // Catch-up burst tick: 3 move packets arrive close together
                for (int k = 0; k < 3; k++) {
                    x += 0.25;
                    nowNs += 4_000_000L;
                    st.onMovePacket(x, 64, 0, true, 0, 0, true, true, false, nowNs);
                }
            } else {
                x += 0.25;
                nowNs += 50_000_000L;
                st.onMovePacket(x, 64, 0, true, 0, 0, true, true, false, nowNs);
            }
            st.flushTick(x, 64, 0, 0, 0, true, false, false, false, false, false, false, 1.0f, 0f, ping, 18f, 16);
        }

        float[] win = st.copyWindow();
        int stallRow = 61 * FeatureSchema.NUM_FEATURES;
        int burstRow = 62 * FeatureSchema.NUM_FEATURES;
        assertEquals(0f, win[stallRow + FeatureSchema.F_PACKETS_PER_TICK], 1e-4f);
        assertEquals(3f, win[burstRow + FeatureSchema.F_PACKETS_PER_TICK], 1e-4f);
        assertTrue(win[burstRow + FeatureSchema.F_PING_MS] > win[stallRow + FeatureSchema.F_PING_MS]);
    }

    @Test
    void rttTrackerDefeatsKeepAliveSpoofingAndPongWithholdingWhileFailingClosedOnStall() {
        RttTracker rtt = new RttTracker();
        long ns = 1_000_000_000L;

        // Before any Pong sample, falls back to KeepAlive latency
        assertFalse(rtt.hasSample());
        assertEquals(85f, rtt.effectivePingMs(85f, ns), 1e-3f);

        // Unknown/vanilla ping IDs must be ignored
        assertFalse(rtt.onPong(12345, ns + 10_000_000L));
        assertFalse(rtt.hasSample());

        // Real 40ms Ping/Pong round-trip
        int id1 = rtt.recordPingSent(ns);
        assertTrue(rtt.onPong(id1, ns + 40_000_000L));
        // Duplicate replay must be ignored
        assertFalse(rtt.onPong(id1, ns + 200_000_000L));
        assertEquals(40f, rtt.getSmoothedRttMs(), 1e-2f);

        // Selective KeepAlive delay (700ms KA while Pong is 40ms) -> uses verified 40ms and flags spoof
        assertEquals(40f, rtt.effectivePingMs(700f, ns + 100_000_000L), 1e-2f);
        assertTrue(rtt.isSpoofSuspected());

        // Selective Pong withholding while client keeps sending gameplay packets -> keeps baseline 40ms
        long t2 = ns + 2_000_000_000L;
        rtt.recordPingSent(t2);
        long t3 = t2 + 4_000_000_000L;
        rtt.onClientPacket(t3 - 50_000_000L);
        assertEquals(40f, rtt.effectivePingMs(800f, t3), 1e-2f);
        assertTrue(rtt.isSpoofSuspected());

        // Genuine connection freeze (no client packets for >500ms) -> fails closed with higher latency
        long t4 = t2 + 5_500_000_000L;
        float stalled = rtt.effectivePingMs(800f, t4);
        assertFalse(rtt.isSpoofSuspected());
        assertTrue(stalled >= 5_000f, "Expected fail-closed stall latency, got " + stalled);
    }

    @Test
    void reachAndFastBreakRespectServerMsptAndHighPingTolerance() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);

        // Reach suppressed during server lag (mspt > maxMsptGrace 70ms), enforced when healthy
        assertNull(ps.checkReach(cfg, 4.9f, 40f, 95f, 1_000L, 3.0f));
        assertNotNull(ps.checkReach(cfg, 4.9f, 40f, 15f, 1_000L, 3.0f));

        // FastBreak suppressed during server lag (never builds streak)
        assertNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 40f, 95f, 2_000L));
        assertNull(ps.checkFastBreak(cfg, 2.0f, 18.0f, 40f, 95f, 2_100L));

        // FastBreak high-ping tolerance: ratio=0.40 is below 0.50 (flags at 20ms)
        // but above 0.50 - 0.15 = 0.35 (safe at 320ms)
        assertNull(ps.checkFastBreak(cfg, 7.2f, 18.0f, 320f, 15f, 5_000L));
        assertNull(ps.checkFastBreak(cfg, 7.2f, 18.0f, 320f, 15f, 5_100L));

        // Blatant FastBreak (ratio=0.15) still flags even at 320ms under healthy MSPT
        assertNull(ps.checkFastBreak(cfg, 2.7f, 18.0f, 320f, 15f, 8_000L));
        assertNotNull(ps.checkFastBreak(cfg, 2.7f, 18.0f, 320f, 15f, 8_100L));
    }
}
