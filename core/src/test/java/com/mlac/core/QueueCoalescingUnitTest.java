package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

final class QueueCoalescingUnitTest {

    private static float[] taggedWindow(float tag) {
        float[] w = new float[FeatureSchema.WINDOW_FLOATS];
        w[0] = tag;
        return w;
    }

    @Test
    void joinEvaluationPhaseIsStaggeredAcrossStride() {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceStride = 10;
        int n = 500;
        int[] buckets = new int[cfg.inferenceStride];
        List<PlayerTelemetryState> players = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "Stag" + i, cfg);
            st.onTeleportOrReset(0, 64, 0, 0, 0, 0);
            players.add(st);
            buckets[st.getInitialEvalOffset()]++;
        }
        // Every phase bucket 0..9 should be populated roughly evenly (~50 each, none > 100)
        for (int b = 0; b < cfg.inferenceStride; b++) {
            assertTrue(buckets[b] > 20 && buckets[b] < 90,
                "Expected staggered phase distribution, bucket " + b + " had " + buckets[b]);
        }

        // First flush after 64 filled ticks spreads across ticks 64..73 instead of all 500 firing on tick 64
        int[] fireTick = new int[cfg.inferenceStride];
        for (PlayerTelemetryState st : players) {
            for (int t = 1; t <= 64 + cfg.inferenceStride; t++) {
                st.onMovePacket(0, 64, 0, true, 0, 0, true, true, false, t * 50_000_000L);
                if (st.flushTick(0, 64, 0, 0, 0, true, false, false, false, false, false, false, 1f, 0f, 20f, 8f, cfg.inferenceStride)) {
                    assertTrue(t >= 64 && t < 64 + cfg.inferenceStride, "Unexpected first eval tick " + t);
                    fireTick[t - 64]++;
                    break;
                }
            }
        }
        int peakSingleTick = Arrays.stream(fireTick).max().orElse(0);
        assertTrue(peakSingleTick < 100, "Expected peak tick submissions << 500, got " + peakSingleTick);
    }

    @Test
    void fiveHundredSimultaneousPlayersAreAllEvaluatedFairly() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 2;
        cfg.queueCapacity = 1024;
        ConcurrentHashMap<Integer, AtomicInteger> counts = new ConcurrentHashMap<>();
        InferenceEngine ie = new InferenceEngine() {
            @Override public float predict(float[] w) {
                counts.computeIfAbsent((int) w[0], k -> new AtomicInteger()).incrementAndGet();
                return 0.05f;
            }
            @Override public String backendName() { return "mock-fast"; }
            @Override public void close() {}
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(ie, cfg, null, s -> {}, e -> {}, e -> {})) {
            for (int i = 0; i < 500; i++) {
                PlayerTelemetryState st = engine.getOrCreate(UUID.randomUUID(), "P" + i);
                engine.submitWindow(st, taggedWindow(i), 20f, 8f);
            }
            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().inferencesRun() < 500 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            var st = engine.status();
            assertEquals(500, st.inferencesRun());
            assertEquals(0, st.droppedWindows());
            assertEquals(0, st.coalescedWindows());
            assertEquals(0, st.queueDepth());
            assertEquals(500, counts.size(), "Every one of the 500 players must be evaluated");
        }
    }

    @Test
    void fifteenHundredSubmissionsAgainst512CapacityCoalescesDuplicatesAndCapsDistinctOverflow() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 1;
        cfg.queueCapacity = 512;
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch firstEntered = new CountDownLatch(1);
        InferenceEngine gated = new InferenceEngine() {
            @Override public float predict(float[] w) {
                firstEntered.countDown();
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return 0.01f;
            }
            @Override public String backendName() { return "mock-gated"; }
            @Override public void close() {}
        };

        // Case A: 500 players x 3 bursts = 1,500 submissions -> coalesces cleanly, 0 dropped!
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(gated, cfg, null, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState[] players = new PlayerTelemetryState[500];
            for (int i = 0; i < 500; i++) players[i] = engine.getOrCreate(UUID.randomUUID(), "C" + i);
            engine.submitWindow(players[0], taggedWindow(0), 20f, 8f);
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS));

            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < 500; i++) {
                    engine.submitWindow(players[i], taggedWindow(i), 20f, 8f);
                }
            }
            var mid = engine.status();
            assertEquals(500, mid.queueDepth(), "Dedup queue must cap at 500 distinct players");
            assertEquals(0, mid.droppedWindows(), "Coalescing duplicates must NOT drop windows");
            assertEquals(1000, mid.coalescedWindows(), "Expected 1,000 duplicate submissions coalesced");
            gate.countDown();

            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().queueDepth() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(5);
            assertEquals(501, engine.status().inferencesRun());
            assertEquals(0, engine.status().queueDepth());
        }

        // Case B: 1,500 DISTINCT players against cap=512 -> capped at 512, remainder dropped, clean recovery!
        CountDownLatch gate2 = new CountDownLatch(1);
        CountDownLatch entered2 = new CountDownLatch(1);
        InferenceEngine gated2 = new InferenceEngine() {
            @Override public float predict(float[] w) {
                entered2.countDown();
                try { gate2.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return 0.01f;
            }
            @Override public String backendName() { return "mock-gated2"; }
            @Override public void close() {}
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(gated2, cfg, null, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState blocker = engine.getOrCreate(UUID.randomUUID(), "Blocker");
            engine.submitWindow(blocker, taggedWindow(-1), 20f, 8f);
            assertTrue(entered2.await(2, TimeUnit.SECONDS));

            for (int i = 0; i < 1500; i++) {
                PlayerTelemetryState st = engine.getOrCreate(UUID.randomUUID(), "D" + i);
                engine.submitWindow(st, taggedWindow(i), 20f, 8f);
            }
            var mid = engine.status();
            assertEquals(512, mid.queueDepth());
            assertTrue(mid.peakQueueDepth() <= 512);
            assertEquals(1500 - 512, mid.droppedWindows());
            gate2.countDown();

            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().inferencesRun() < 513 && System.currentTimeMillis() < deadline) Thread.sleep(5);
            assertEquals(0, engine.status().queueDepth());
            assertEquals(513, engine.status().inferencesRun());
        }
    }

    @Test
    void sustainedSlowdownDegradesFairlyWithoutStarvingAnyPlayerOrUpdatingScorerOnDrop() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 2;
        cfg.queueCapacity = 64;
        int n = 20;
        ConcurrentHashMap<Integer, AtomicInteger> runsPerPlayer = new ConcurrentHashMap<>();
        InferenceEngine slow = new InferenceEngine() {
            @Override public float predict(float[] w) {
                try { Thread.sleep(3); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                runsPerPlayer.computeIfAbsent((int) w[0], k -> new AtomicInteger()).incrementAndGet();
                return 0.05f;
            }
            @Override public String backendName() { return "mock-slow"; }
            @Override public void close() {}
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(slow, cfg, null, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState[] players = new PlayerTelemetryState[n];
            for (int i = 0; i < n; i++) players[i] = engine.getOrCreate(UUID.randomUUID(), "S" + i);

            // Submit 30 waves faster than 2 threads @ 3ms/inf can drain
            for (int wave = 0; wave < 30; wave++) {
                for (int i = 0; i < n; i++) {
                    engine.submitWindow(players[i], taggedWindow(i), 20f, 8f);
                }
                Thread.sleep(5);
            }
            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().queueDepth() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(5);

            var st = engine.status();
            assertEquals(0, st.droppedWindows(), "Coalescing must keep queue <= 20 (zero drops)");
            assertTrue(st.coalescedWindows() > 0, "Expected coalescing under sustained slowdown");
            assertEquals(n, runsPerPlayer.size(), "No player may be starved under sustained slowdown");
            int minRuns = runsPerPlayer.values().stream().mapToInt(AtomicInteger::get).min().orElse(0);
            int maxRuns = runsPerPlayer.values().stream().mapToInt(AtomicInteger::get).max().orElse(0);
            assertTrue(minRuns >= 2, "Expected every player to be evaluated multiple times, min=" + minRuns);
            assertTrue(maxRuns - minRuns <= 2, "Expected fair round-robin balance, min=" + minRuns + " max=" + maxRuns);
            // Missing/coalesced windows must NOT poison scorer as innocent/guilty
            for (PlayerTelemetryState p : players) {
                assertEquals(0.0f, p.getScorer().getBuffer(), 1e-5f);
            }
        }
    }

    @Test
    void disconnectedPlayerPendingAndInFlightJobsAreCancelledCleanly() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 1;
        cfg.queueCapacity = 64;
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch inFlightEntered = new CountDownLatch(1);
        List<Integer> executed = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger alerts = new AtomicInteger();

        InferenceEngine ie = new InferenceEngine() {
            @Override public float predict(float[] w) {
                int tag = (int) w[0];
                if (tag == 1) {
                    inFlightEntered.countDown();
                    try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                executed.add(tag);
                return 0.99f; // Would alert if not cancelled on disconnect
            }
            @Override public String backendName() { return "mock-dc"; }
            @Override public void close() {}
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(ie, cfg, null, s -> {}, e -> alerts.incrementAndGet(), e -> {})) {
            PlayerTelemetryState pInFlight = engine.getOrCreate(UUID.randomUUID(), "Leaving1");
            PlayerTelemetryState pPending = engine.getOrCreate(UUID.randomUUID(), "Leaving2");
            PlayerTelemetryState pStay = engine.getOrCreate(UUID.randomUUID(), "Staying");

            engine.submitWindow(pInFlight, taggedWindow(1), 20f, 8f);
            assertTrue(inFlightEntered.await(2, TimeUnit.SECONDS));
            engine.submitWindow(pPending, taggedWindow(2), 20f, 8f);
            engine.submitWindow(pStay, taggedWindow(3), 20f, 8f);

            // Disconnect both pInFlight and pPending before gate opens
            engine.remove(pInFlight.getPlayerId());
            engine.remove(pPending.getPlayerId());
            assertEquals(1, engine.status().queueDepth(), "Pending disconnected player must be removed from queue");

            gate.countDown();
            long deadline = System.currentTimeMillis() + 3_000L;
            while (!executed.contains(3) && System.currentTimeMillis() < deadline) Thread.sleep(5);

            assertFalse(executed.contains(2), "Pending disconnected player must never run inference");
            assertEquals(0, alerts.get(), "In-flight disconnected player must never fire alerts");
            assertEquals(0.0f, pInFlight.getScorer().getBuffer(), 1e-5f);
            assertEquals(0, engine.status().queueDepth());
        }
    }

    @Test
    void concurrentSnapshotReplacementNeverMutatesInFlightWindow() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 1;
        cfg.queueCapacity = 64;
        CountDownLatch inFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<Float> observedTags = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean mutationDetected = new AtomicBoolean(false);

        InferenceEngine ie = new InferenceEngine() {
            @Override public float predict(float[] w) {
                float startTag = w[0];
                if (startTag == 1.0f) {
                    inFirst.countDown();
                    try { releaseFirst.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                for (int i = 0; i < w.length; i++) {
                    if (i == 0 && w[i] != startTag) mutationDetected.set(true);
                }
                observedTags.add(startTag);
                return 0.01f;
            }
            @Override public String backendName() { return "mock-snap"; }
            @Override public void close() {}
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(ie, cfg, null, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState p = engine.getOrCreate(UUID.randomUUID(), "Snap");
            engine.submitWindow(p, taggedWindow(1.0f), 20f, 8f);
            assertTrue(inFirst.await(2, TimeUnit.SECONDS));

            // Replace pending snapshot multiple times while snapshot 1.0 is actively executing
            engine.submitWindow(p, taggedWindow(2.0f), 20f, 8f);
            engine.submitWindow(p, taggedWindow(3.0f), 20f, 8f);
            engine.submitWindow(p, taggedWindow(4.0f), 20f, 8f);
            assertEquals(1, engine.status().queueDepth());
            assertEquals(2, engine.status().coalescedWindows());

            releaseFirst.countDown();
            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().inferencesRun() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5);

            assertFalse(mutationDetected.get(), "In-flight snapshot must never be mutated");
            assertEquals(List.of(1.0f, 4.0f), observedTags, "Worker must run 1.0 then newest coalesced 4.0");
        }
    }

    @Test
    void recordingIsNotDroppedWhenInferenceCoalesces() throws Exception {
        Path tmp = Files.createTempDirectory("mlac-rec-coal");
        try {
            ScoringConfig cfg = new ScoringConfig();
            cfg.inferenceThreads = 1;
            cfg.queueCapacity = 64;
            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch entered = new CountDownLatch(1);
            InferenceEngine gated = new InferenceEngine() {
                @Override public float predict(float[] w) {
                    entered.countDown();
                    try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return 0.01f;
                }
                @Override public String backendName() { return "mock-rec"; }
                @Override public void close() {}
            };
            try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(gated, cfg, tmp, s -> {}, e -> {}, e -> {})) {
                PlayerTelemetryState p = engine.getOrCreate(UUID.randomUUID(), "RecPlayer");
                p.setRecordLabel("legit");
                engine.submitWindow(p, taggedWindow(1), 20f, 8f);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 2; i <= 5; i++) {
                    engine.submitWindow(p, taggedWindow(i), 20f, 8f);
                }
                assertEquals(3, engine.status().coalescedWindows());
                gate.countDown();
            }
            Path out = tmp.resolve("recordings/legit.jsonl");
            assertTrue(Files.exists(out));
            long lines = Files.readAllLines(out).stream().filter(s -> !s.isBlank()).count();
            assertEquals(5, lines, "All 5 recorded training windows must be persisted even though inference coalesced");
        } finally {
            Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        }
    }

    @Test
    void dynamicBatchingCoalescesMultiplePlayersAndHandlesBatchFallback() throws Exception {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 1;
        cfg.queueCapacity = 256;
        cfg.batchMaxSize = 32;
        cfg.batchWaitMs = 5;

        AtomicInteger batchCalls = new AtomicInteger();
        AtomicInteger maxSeenBatch = new AtomicInteger();
        ConcurrentHashMap<Integer, AtomicInteger> scoredTags = new ConcurrentHashMap<>();
        InferenceEngine batchedMock = new InferenceEngine() {
            @Override public float predict(float[] w) {
                scoredTags.computeIfAbsent((int) w[0], k -> new AtomicInteger()).incrementAndGet();
                return 0.05f;
            }
            @Override public float[] predictBatch(float[][] windows) {
                batchCalls.incrementAndGet();
                maxSeenBatch.accumulateAndGet(windows.length, Math::max);
                float[] out = new float[windows.length];
                for (int i = 0; i < windows.length; i++) {
                    scoredTags.computeIfAbsent((int) windows[i][0], k -> new AtomicInteger()).incrementAndGet();
                    out[i] = 0.05f;
                }
                return out;
            }
            @Override public int preferredBatchSize() { return 32; }
            @Override public String backendName() { return "mock-batched"; }
        };

        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(batchedMock, cfg, null, s -> {}, e -> {}, e -> {})) {
            for (int i = 0; i < 64; i++) {
                PlayerTelemetryState st = engine.getOrCreate(UUID.randomUUID(), "B" + i);
                engine.submitWindow(st, taggedWindow(i), 20f, 8f);
            }
            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().inferencesRun() < 64 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(64, engine.status().inferencesRun());
            assertEquals(64, scoredTags.size());
            assertTrue(batchCalls.get() >= 2 && batchCalls.get() <= 4,
                "Expected 64 players to execute in ~2-4 batches, got " + batchCalls.get());
            assertTrue(maxSeenBatch.get() >= 16, "Expected large batch size, maxSeen=" + maxSeenBatch.get());
            assertTrue(engine.avgBatchSize() >= 16.0, "Expected high avg batch size, got " + engine.avgBatchSize());
        }

        // If predictBatch throws, worker must fall back cleanly to per-window predict()
        AtomicInteger singleFallbacks = new AtomicInteger();
        InferenceEngine flakyBatch = new InferenceEngine() {
            @Override public float predict(float[] w) {
                singleFallbacks.incrementAndGet();
                return 0.05f;
            }
            @Override public float[] predictBatch(float[][] windows) {
                throw new RuntimeException("simulated batch failure");
            }
            @Override public int preferredBatchSize() { return 16; }
            @Override public String backendName() { return "mock-flaky"; }
        };
        try (AsyncAntiCheatEngine engine = new AsyncAntiCheatEngine(flakyBatch, cfg, null, s -> {}, e -> {}, e -> {})) {
            for (int i = 0; i < 8; i++) {
                PlayerTelemetryState st = engine.getOrCreate(UUID.randomUUID(), "F" + i);
                engine.submitWindow(st, taggedWindow(i), 20f, 8f);
            }
            long deadline = System.currentTimeMillis() + 3_000L;
            while (engine.status().inferencesRun() < 8 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(8, engine.status().inferencesRun());
            assertTrue(singleFallbacks.get() >= 8);
        }
    }
}
