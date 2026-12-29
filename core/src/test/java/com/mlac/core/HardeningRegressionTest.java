package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HardeningRegressionTest {

    @Test
    void relogRetainsNonStaleEvidenceUntilDecayOrClear(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        cfg.evidenceDecayMs = 60_000L;
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        UUID id = UUID.randomUUID();
        long t = System.currentTimeMillis();

        // Hit 1 honeypot bait entity
        assertNull(engine.recordSignal(id, "Relogger", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 1", 40f, 12f, 50, t));
        // Disconnect and rejoin immediately -> evidence MUST survive
        engine.removePlayer(id);
        assertFalse(engine.onPlayerJoin(id, "Relogger"));
        assertTrue(engine.summarizePlayer(id, t + 1_000L).contains("esp=1"), "Expected esp=1 retained across relog");

        // Second hit after relog completes Tier 1 ban
        AutoBanEngine.BanDecision dec = engine.recordSignal(id, "Relogger", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 2", 40f, 12f, 50, t + 5_000L);
        assertNotNull(dec);
        assertEquals(1, bans.size());

        // Stale evidence eviction removes empty/decayed players cleanly
        UUID stale = UUID.randomUUID();
        engine.recordSignal(stale, "Old", AutoBanEngine.SignalType.PHYSICS, "old", 40f, 12f, 50, t);
        engine.evictStaleEvidence(t + 120_000L);
        assertTrue(engine.summarizePlayer(stale, t + 120_000L).contains("pts=0/"), "Expected stale evidence evicted");
    }

    @Test
    void reloadPropagatesScoringConfigToExistingPlayers(@TempDir Path tempDir) {
        ScoringConfig cfg = new ScoringConfig();
        cfg.alertWindowProb = 0.85f;
        cfg.recentWindowCount = 6;
        InferenceEngine dummy = dummyEngine(0.50f);

        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(dummy, cfg, tempDir, s -> {}, e -> {}, e -> {})) {
            UUID id = UUID.randomUUID();
            PlayerTelemetryState st = engine.getOrCreate(id, "OnlinePlayer");
            WindowScorer scorer = st.getScorer();

            // Prime scorer with old config
            scorer.update(0.75f, 20f, 10f, 1_000L);
            scorer.update(0.75f, 20f, 10f, 2_000L);

            // Reload with tighter config + different window count
            ScoringConfig reloaded = new ScoringConfig();
            reloaded.alertWindowProb = 0.70f;
            reloaded.alertAggScore = 0.70f;
            reloaded.alertBufferThreshold = 0.1f;
            reloaded.cheatGrowThreshold = 0.60f;
            reloaded.recentWindowCount = 3;
            engine.setConfig(reloaded);

            assertSame(reloaded, scorer.getConfig(), "Online player's WindowScorer must adopt reloaded config immediately");
            var res = scorer.update(0.75f, 20f, 10f, 5_000L);
            assertTrue(res.shouldAlert(), "Expected alert under reloaded lower threshold");
        }
    }

    @Test
    void continuousHurtActiveDoesNotGrantIndefiniteGrace() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 80, 0, 0);

        boolean flagged = false;
        double y = 80.0;
        long t = 1_000L;

        // Player takes continuous damage (e.g. fire/poison/cactus) for 45 ticks while spoofing NoFall
        for (int i = 0; i < 45; i++) {
            y -= 0.4;
            var act = ps.tick(cfg, 0, y, 0, true, false, false, false, false, false, false, false, false, -1, -1, true, 20f, 10f, t + i * 50L);
            if (act.alertDetail() != null && act.alertDetail().startsWith("NOFALL")) {
                flagged = true;
            }
        }
        assertTrue(flagged, "Continuous hurtActive must NOT grant permanent NoFall immunity after initial rising edge");
    }

    @Test
    void velocitySkipMatchesExactVectorWithoutSwallowingOtherKb() {
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);

        long t = 10_000L;
        ps.markSkipExpectedVelocity(0.45, 0.36, -0.10, t);

        // Unrelated knockback packet must NOT be swallowed
        assertFalse(ps.consumeSkipExpectedVelocity(-0.40, 0.36, 0.25, t + 20L));
        // Exact self-sent re-application packet MUST be skipped once
        assertTrue(ps.consumeSkipExpectedVelocity(0.45, 0.36, -0.10, t + 40L));
        // Replay must NOT skip twice
        assertFalse(ps.consumeSkipExpectedVelocity(0.45, 0.36, -0.10, t + 60L));
    }

    @Test
    void elytraBobbingHoverFlagsWhileVanillaGlideStaysSilent() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState bob = new PhysicsState();
        bob.reset(0, 120, 0, 0);
        long t = 1_000L;
        double y = 120.0;
        boolean flagged = false;
        // Cheat adds +/-0.025 sinusoidal bobbing to evade |dy| < 0.015
        for (int i = 0; i < 40; i++) {
            double dy = Math.sin(i * 0.9) * 0.025;
            y += dy;
            bob.tick(cfg, i * 1.1, y, 0, false, false, false, false, true, false, false, false, false, -1, -1, false, 10f, 5f, t + i * 50L);
            String alert = bob.checkElytraFly(cfg, true, false, false, false, false, false, false, false, 5f, t + i * 50L);
            if (alert != null && alert.contains("elytra-bob-hover")) {
                flagged = true;
            }
        }
        assertTrue(flagged, "Expected bobbing Elytra hover to be caught by energy window");
    }

    @Test
    void hugeJumpWithoutTeleportPreservesTrackedFallDistance() {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 100, 0, 0);
        long t = 1_000L;

        // Consume initial reset teleport allowance
        ps.tick(cfg, 0, 100, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t);
        ps.tick(cfg, 0, 100, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t + 50L);

        // Fall normally 3 ticks spoofing onGround=true, then blink 7 blocks straight down without a server teleport
        double y = 100.0;
        for (int i = 1; i <= 3; i++) {
            y -= 0.5;
            ps.tick(cfg, 0, y, 0, true, false, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t + 100L + i * 50L);
        }
        y -= 7.0;
        ps.tick(cfg, 0, y, 0, true, false, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t + 300L);
        var land = ps.tick(cfg, 0, y, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t + 350L);
        assertTrue(land.enforceFallDistance() >= 8.0, "Expected fall distance preserved across unverified >6b drop, got " + land.enforceFallDistance());
    }

    @Test
    void concurrentTimerWritesAndTicksStaySafe() throws Exception {
        PhysicsConfig cfg = new PhysicsConfig();
        PhysicsState ps = new PhysicsState();
        ps.reset(0, 64, 0, 0);
        AtomicReference<Throwable> err = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(2);

        Thread producer = new Thread(() -> {
            try {
                long t = 1_000L;
                for (int i = 0; i < 5_000; i++) {
                    ps.recordMovePacketTime(t + i * 50L);
                }
            } catch (Throwable ex) {
                err.compareAndSet(null, ex);
            } finally {
                done.countDown();
            }
        });
        Thread consumer = new Thread(() -> {
            try {
                long t = 1_000L;
                for (int i = 0; i < 5_000; i++) {
                    ps.tick(cfg, i * 0.2, 64, 0, true, true, false, false, false, false, false, false, false, -1, -1, false, 20f, 10f, t + i * 50L);
                }
            } catch (Throwable ex) {
                err.compareAndSet(null, ex);
            } finally {
                done.countDown();
            }
        });
        producer.start();
        consumer.start();
        done.await();
        assertNull(err.get(), "Concurrent timer access threw: " + err.get());
    }

    @Test
    void pureJavaScratchBufferReuseIsDeterministic() throws Exception {
        String weightsJson;
        try (InputStream is = getClass().getResourceAsStream("/mlac/model_weights.json")) {
            assertNotNull(is);
            weightsJson = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (PureJavaInferenceEngine eng = new PureJavaInferenceEngine(weightsJson)) {
            Random rng = new Random(99);
            float[] w1 = new float[FeatureSchema.WINDOW_FLOATS];
            float[] w2 = new float[FeatureSchema.WINDOW_FLOATS];
            for (int i = 0; i < w1.length; i++) {
                w1[i] = (float) rng.nextGaussian();
                w2[i] = (float) (rng.nextGaussian() * 2.0);
            }
            float p1a = eng.predict(w1);
            eng.predict(w2);
            float p1b = eng.predict(w1);
            assertEquals(p1a, p1b, 0.0f, "Scratch buffer reuse must not leak state between inferences");
        }
    }

    @Test
    void bufferedRecorderWritesAndFlushesCleanly(@TempDir Path tempDir) throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(dummyEngine(0.1f), cfg, tempDir, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState st = engine.getOrCreate(UUID.randomUUID(), "RecPlayer");
            st.setRecordLabel("legit");
            float[] w = new float[FeatureSchema.WINDOW_FLOATS];
            for (int i = 0; i < 3; i++) {
                engine.submitRecordOnly(st, w, 20f, 10f);
            }
            engine.flushRecordWriters();
        }
        Path file = tempDir.resolve("recordings").resolve("legit.jsonl");
        assertTrue(Files.isRegularFile(file));
        assertEquals(3, Files.readAllLines(file, StandardCharsets.UTF_8).size());
    }

    private static InferenceEngine dummyEngine(float value) {
        return new InferenceEngine() {
            @Override
            public float predict(float[] window) {
                return value;
            }

            @Override
            public String backendName() {
                return "dummy-test";
            }
        };
    }
}
