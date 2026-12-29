package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HardeningAndSpecialistsTest {

    @Test
    void toggleCheaterBurstTrackerCatches2sOn10sOffAndRespectsSafetyGates() {
        ScoringConfig cfg = new ScoringConfig();
        cfg.punishmentAction = "AUTOBAN";
        WindowScorer scorer = new WindowScorer(cfg);

        long t = 10_000L;
        // Prime with normal legit gameplay so the ring buffer starts cold like a real fight
        for (int i = 0; i < 6; i++) {
            scorer.update(0.05f, 40f, 12f, t);
            t += 500L;
        }
        int burstSignals = 0;
        for (int fight = 0; fight < 7; fight++) {
            // 2s ON (4 evaluations @ 0.5s stride)
            for (int i = 0; i < 4; i++) {
                scorer.update(0.98f, 40f, 12f, t);
                if (scorer.consumeBurstSignal()) {
                    burstSignals++;
                }
                t += 500L;
            }
            // 10s OFF (20 evaluations @ 0.5s stride) -> fast buffer decays back to 0
            for (int i = 0; i < 20; i++) {
                scorer.update(0.05f, 40f, 12f, t);
                if (scorer.consumeBurstSignal()) {
                    burstSignals++;
                }
                t += 500L;
            }
            assertEquals(0f, scorer.getBuffer(), 1e-4f, "Fast buffer should decay to 0 during 10s off");
        }
        // Fight 1 stores burst #1 silently; fights 2..7 each emit a burst signal
        assertEquals(6, burstSignals, "Expected bursts 2..7 to emit despite buffer decay");

        // Fail-closed: single-window spikes, high ping, server lag, and KICK mode never emit
        WindowScorer gated = new WindowScorer(cfg);
        long gt = 100_000L;
        for (int i = 0; i < 6; i++) {
            gated.update(0.99f, 40f, 12f, gt);
            assertFalse(gated.consumeBurstSignal());
            gt += 500L;
            gated.update(0.05f, 40f, 12f, gt);
            assertFalse(gated.consumeBurstSignal());
            gt += 10_000L;
        }
        assertEquals(0, gated.getRecentBurstCount(gt));

        // High ping (300ms > burstHardMaxPingMs=250ms) and high MSPT (90 > 75) suppressed
        for (int i = 0; i < 4; i++) {
            gated.update(0.99f, 300f, 12f, gt);
            assertFalse(gated.consumeBurstSignal());
            gt += 500L;
        }
        for (int i = 0; i < 4; i++) {
            gated.update(0.99f, 40f, 90f, gt);
            assertFalse(gated.consumeBurstSignal());
            gt += 500L;
        }
        assertEquals(0, gated.getRecentBurstCount(gt));

        // Moderate/fake ping (180ms in 150..250ms): earns 1 pt per burst -> needs 4 fights (not 2)
        WindowScorer midPing = new WindowScorer(cfg);
        long mt = 150_000L;
        int midEmits = 0;
        for (int fight = 0; fight < 4; fight++) {
            midPing.update(0.98f, 180f, 12f, mt);
            if (midPing.consumeBurstSignal()) midEmits++;
            mt += 500L;
            midPing.update(0.98f, 180f, 12f, mt);
            if (midPing.consumeBurstSignal()) midEmits++;
            mt += 10_000L;
        }
        assertEquals(1, midEmits, "180ms fake-pinger must still emit on fight 4 (4 pts), never stay immune");

        // Sub-1s extreme toggle (p>=0.992 single window -> 1 pt each, 4 separate spikes emit; 0.95 glitch -> 0 pts)
        WindowScorer subSec = new WindowScorer(cfg);
        long st = 300_000L;
        int subEmits = 0;
        for (int i = 0; i < 4; i++) {
            subSec.update(0.995f, 40f, 12f, st);
            if (subSec.consumeBurstSignal()) subEmits++;
            st += 500L;
            subSec.update(0.05f, 40f, 12f, st);
            assertFalse(subSec.consumeBurstSignal());
            st += 10_000L;
        }
        assertEquals(1, subEmits, "4 separate extreme single-window spikes must emit");

        // Normal 2s blatant toggle (p=0.995 >= 0.992) MUST still upgrade from 1->2 pts on window 2
        WindowScorer blatant = new WindowScorer(cfg);
        long bt = 400_000L;
        blatant.update(0.995f, 40f, 12f, bt);
        assertFalse(blatant.consumeBurstSignal());
        blatant.update(0.995f, 40f, 12f, bt + 500L);
        assertEquals(2, blatant.getRecentBurstPoints(bt + 600L));

        // KICK mode never emits burst signals
        ScoringConfig kickCfg = new ScoringConfig();
        kickCfg.punishmentAction = "KICK";
        WindowScorer kickScorer = new WindowScorer(kickCfg);
        long kt = 200_000L;
        for (int fight = 0; fight < 3; fight++) {
            for (int i = 0; i < 4; i++) {
                kickScorer.update(0.99f, 30f, 10f, kt);
                assertFalse(kickScorer.consumeBurstSignal());
                kt += 500L;
            }
            kt += 10_000L;
        }

        // Window expiry clears old bursts
        WindowScorer exp = new WindowScorer(cfg);
        long et = 1_000_000L;
        exp.update(0.98f, 30f, 10f, et);
        exp.update(0.98f, 30f, 10f, et + 500L);
        assertEquals(1, exp.getRecentBurstCount(et + 1_000L));
        assertEquals(0, exp.getRecentBurstCount(et + cfg.burstWindowMs + 2_000L));
    }

    @Test
    void honeypotEspIdleLookAndOreMinSizeAndNeighborRestore() {
        HoneypotEspTrap esp = new HoneypotEspTrap();
        long t = 50_000L;
        esp.recordSpawnRandomized(1234, UUID.randomUUID(), 10, 64, 10, t, 1.2);
        assertNull(esp.maybeNextIdleLook(t + 100L), "Should not rotate immediately after spawn");
        float[] look = esp.maybeNextIdleLook(t + 2_000L);
        assertNotNull(look, "Should produce idle rotation after interval");
        assertTrue(look[0] >= -180f && look[0] <= 180f);
        assertTrue(look[1] >= -35f && look[1] <= 35f);

        assertEquals(1, HoneypotOreTrap.minVeinSize("emerald"));
        assertEquals(1, HoneypotOreTrap.minVeinSize("ancient_debris"));
        assertEquals(2, HoneypotOreTrap.minVeinSize("diamond"));
        assertEquals(3, HoneypotOreTrap.minVeinSize("iron"));
        assertEquals(3, HoneypotOreTrap.minVeinSize("coal"));

        HoneypotOreTrap ore = new HoneypotOreTrap();
        // Off-axis vein relative to tunnel origin (0,0) heading +Z (0,1)
        ore.recordPlacedVein(
            List.of(new int[]{6, -20, 10}, new int[]{7, -20, 10}),
            "deepslate_diamond_ore", t, true, 0.0, 0.0, 0.0, 1.0
        );
        // Owning player off-axis break keeps vein armed
        assertTrue(ore.onStartBreak(5, -20, 10).positionsToRestore().isEmpty());
        assertEquals(1, ore.activeCount());
        // ANOTHER player breaking adjacent block unconditionally exposes & restores full vein
        List<int[]> restored = ore.onNeighborExposed(5, -20, 10);
        assertEquals(2, restored.size());
        assertEquals(0, ore.activeCount());
    }

    @Test
    void scaffoldDetectorFlagsBotsAndIgnoresNinjaBridging() {
        ScaffoldDetector det = new ScaffoldDetector();
        long t = 10_000L;

        // Legit Ninja/SpeedBridge (periodic sneaking) must never flag
        for (int i = 0; i < 20; i++) {
            boolean sneak = (i % 2) == 0;
            assertNull(det.onBlockPlace(i, 63, 0, i - 0.5, 64.0, 0.5, 76f, sneak, false, false, false, 40f, 12f, t + i * 240L));
        }

        // High ping suppressed
        for (int i = 0; i < 15; i++) {
            assertNull(det.onBlockPlace(i, 63, 0, i - 0.5, 64.0, 0.5, 78f, false, false, false, false, 300f, 12f, t + 10_000L + i * 200L));
        }

        // Blatant zero-sneak robotic-rhythm scaffold
        det.reset();
        String rhythmAlert = null;
        long rt = 30_000L;
        for (int i = 0; i < 12; i++) {
            long jitter = (i % 2 == 0) ? 2L : -2L;
            String res = det.onBlockPlace(i, 63, 0, i - 0.5, 64.0, 0.5, 65f, false, false, false, false, 35f, 12f, rt);
            if (res != null) rhythmAlert = res;
            rt += 200L + jitter;
        }
        assertNotNull(rhythmAlert);
        assertTrue(rhythmAlert.contains("zero-sneak rhythm"), rhythmAlert);

        // Unsneaked steep downward pitch-lock scaffold (even with varied intervals)
        det.reset();
        String pitchAlert = null;
        long pt = 60_000L;
        long[] varied = {210, 290, 180, 310, 230, 275, 195, 320, 250, 260};
        for (int i = 0; i < varied.length; i++) {
            String res = det.onBlockPlace(i, 63, 0, i - 0.5, 64.0, 0.5, 79f, false, false, false, false, 35f, 12f, pt);
            if (res != null) pitchAlert = res;
            pt += varied[i];
        }
        assertNotNull(pitchAlert);
        assertTrue(pitchAlert.contains("pitch-lock"), pitchAlert);
    }

    @Test
    void inventoryMacroDetectorFlagsChestStealerAndAutoTotemButNotLegit() {
        InventoryMacroDetector det = new InventoryMacroDetector();
        long t = 10_000L;

        // Legit human container looting (varied 140-260ms gaps)
        long[] humanGaps = {180, 240, 155, 210, 260, 145, 230, 190};
        for (int i = 0; i < humanGaps.length; i++) {
            assertNull(det.onContainerClick(5, i, 0, true, false, 30f, 12f, t));
            t += humanGaps[i];
        }

        // Blatant ChestStealer (<= 30ms gaps)
        String csAlert = null;
        t += 5_000L;
        for (int i = 0; i < 8; i++) {
            String res = det.onContainerClick(6, i, 0, true, false, 30f, 12f, t);
            if (res != null) csAlert = res;
            t += 25L;
        }
        assertNotNull(csAlert);
        assertTrue(csAlert.startsWith("CHEST_STEALER"), csAlert);

        // AutoTotem post-pop (< 250ms twice) requires actual totem item (non-totem swap ignored)
        det.reset();
        t = 100_000L;
        det.onTotemPop(t);
        assertNull(det.onContainerClick(0, 45, 40, true, false, false, 30f, 12f, t + 100L));
        t += 15_000L;
        det.onTotemPop(t);
        assertNull(det.onContainerClick(0, 45, 40, true, false, false, 30f, 12f, t + 100L), "Non-totem swap must not count as AUTO_TOTEM");

        det.reset();
        t = 150_000L;
        det.onTotemPop(t);
        assertNull(det.onContainerClick(0, 45, 40, true, false, true, 30f, 12f, t + 120L));
        t += 15_000L;
        det.onTotemPop(t);
        String totemAlert = det.onContainerClick(0, 45, 40, true, false, true, 30f, 12f, t + 110L);
        assertNotNull(totemAlert);
        assertTrue(totemAlert.startsWith("AUTO_TOTEM"), totemAlert);

        // AutoTotem moving-inventory offhand swaps (3x while moving fast)
        det.reset();
        t = 200_000L;
        assertNull(det.onContainerClick(0, 45, 0, true, true, 30f, 12f, t));
        assertNull(det.onContainerClick(0, 45, 0, true, true, 30f, 12f, t + 2_000L));
        String moveAlert = det.onContainerClick(0, 45, 0, true, true, 30f, 12f, t + 4_000L);
        assertNotNull(moveAlert);
        assertTrue(moveAlert.startsWith("AUTO_TOTEM"), moveAlert);
    }

    @Test
    void asyncEngineCountsBatchFallbacksWhenPredictBatchFails() throws Exception {
        InferenceEngine flaky = new InferenceEngine() {
            @Override public float predict(float[] window) { return 0.1f; }
            @Override public float[] predictBatch(float[][] windows) { throw new RuntimeException("boom"); }
            @Override public int preferredBatchSize() { return 8; }
            @Override public String backendName() { return "flaky-batched"; }
            @Override public void close() {}
        };
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceThreads = 1;
        cfg.batchMaxSize = 8;
        cfg.batchWaitMs = 20;
        try (AsyncAntiCheatEngine eng = new AsyncAntiCheatEngine(flaky, cfg, null, s -> {}, e -> {}, e -> {})) {
            PlayerTelemetryState p1 = eng.getOrCreate(UUID.randomUUID(), "P1");
            PlayerTelemetryState p2 = eng.getOrCreate(UUID.randomUUID(), "P2");
            eng.submitWindow(p1, new float[FeatureSchema.WINDOW_FLOATS], 30f, 10f);
            eng.submitWindow(p2, new float[FeatureSchema.WINDOW_FLOATS], 30f, 10f);
            long deadline = System.currentTimeMillis() + 2_000L;
            while (eng.status().inferencesRun() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(2L, eng.status().inferencesRun());
            assertEquals(1L, eng.batchFallbacks());
        }
    }

    @Test
    void autoBanSupportsScaffoldAndInventoryMacroTier3(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);
        long t = 9_000_000L;

        UUID scafId = UUID.randomUUID();
        for (int i = 0; i < 4; i++) {
            assertNull(engine.recordSignal(scafId, "ScafBot", AutoBanEngine.SignalType.SCAFFOLD, "scaf " + i, 30f, 10f, 50, t + i * 20_000L));
        }
        assertTrue(engine.summarizePlayer(scafId, t + 70_000L).contains("scaf=50(s=4)"));
        AutoBanEngine.BanDecision scafDec = engine.recordSignal(scafId, "ScafBot", AutoBanEngine.SignalType.SCAFFOLD, "scaf 4", 30f, 10f, 50, t + 4 * 20_000L);
        assertNotNull(scafDec);
        assertEquals("TIER3_SUSTAINED_SCAFFOLD", scafDec.tier());

        UUID invId = UUID.randomUUID();
        for (int i = 0; i < 4; i++) {
            assertNull(engine.recordSignal(invId, "InvBot", AutoBanEngine.SignalType.INVENTORY_MACRO, "inv " + i, 30f, 10f, 50, t + i * 20_000L));
        }
        assertTrue(engine.summarizePlayer(invId, t + 70_000L).contains("inv=50(s=4)"));
        AutoBanEngine.BanDecision invDec = engine.recordSignal(invId, "InvBot", AutoBanEngine.SignalType.INVENTORY_MACRO, "inv 4", 30f, 10f, 50, t + 4 * 20_000L);
        assertNotNull(invDec);
        assertEquals("TIER3_SUSTAINED_INVENTORY_MACRO", invDec.tier());

        assertEquals(2, bans.size());
    }

    @Test
    void containerClickTimestampFifoPreservesOrderAcrossBurst() {
        PlayerTelemetryState st = new PlayerTelemetryState(UUID.randomUUID(), "BurstTest", new ScoringConfig());
        st.recordContainerClickNettyMs(1000L);
        st.recordContainerClickNettyMs(1140L);
        st.recordContainerClickNettyMs(1295L);
        assertEquals(1000L, st.consumeContainerClickNettyMs(9999L));
        assertEquals(1140L, st.consumeContainerClickNettyMs(9999L));
        assertEquals(1295L, st.consumeContainerClickNettyMs(9999L));
        assertEquals(9999L, st.consumeContainerClickNettyMs(9999L));
    }
}
