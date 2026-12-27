package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AutoBanUnitTest {

    @Test
    void honeypotTwoHitsTriggerPermanentBanAndLatchOnce(@TempDir Path tempDir) throws Exception {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        UUID id = UUID.randomUUID();
        long t = 1_000_000L;

        assertNull(engine.recordSignal(id, "Cheater", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 1", 40f, 12f, 50, t));
        assertTrue(bans.isEmpty());

        AutoBanEngine.BanDecision dec = engine.recordSignal(id, "Cheater", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 2", 40f, 12f, 50, t + 40_000L);
        assertNotNull(dec);
        assertEquals("TIER1_HONEYPOT_ESP", dec.tier());
        assertEquals(AutoBanConfig.Mode.BAN, dec.mode());
        assertEquals(1, bans.size());

        // One-shot latch prevents duplicate bans
        assertNull(engine.recordSignal(id, "Cheater", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 3", 40f, 12f, 50, t + 80_000L));
        assertEquals(1, bans.size());

        Path evidenceFile = tempDir.resolve("evidence").resolve("bans.jsonl");
        assertTrue(Files.isRegularFile(evidenceFile));
        assertTrue(Files.readString(evidenceFile).contains("TIER1_HONEYPOT_ESP"));
    }

    @Test
    void mlAloneNeverBansButCorroboratedConsensusDoes(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        UUID id = UUID.randomUUID();
        long t = 2_000_000L;

        for (int i = 0; i < 10; i++) {
            assertNull(engine.recordSignal(id, "Suspect", AutoBanEngine.SignalType.ML, "ml " + i, 50f, 15f, 100, t + i * 20_000L));
        }
        assertTrue(bans.isEmpty(), "ML alone must never permanently ban");

        // Add 2 cooldown-separated physics violations -> 50 (ML) + 50 (Physics) = 100
        assertNull(engine.recordSignal(id, "Suspect", AutoBanEngine.SignalType.PHYSICS, "fly 1", 50f, 15f, 100, t + 250_000L));
        AutoBanEngine.BanDecision dec = engine.recordSignal(id, "Suspect", AutoBanEngine.SignalType.PHYSICS, "fly 2", 50f, 15f, 100, t + 260_000L);
        assertNotNull(dec);
        assertEquals("TIER2_CONSENSUS", dec.tier());
        assertEquals(1, bans.size());
    }

    @Test
    void safetyGatesSuppressLagPostLagHighPingAndGrace(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        UUID id = UUID.randomUUID();
        long t = 3_000_000L;

        // High ping ignored
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 1", 400f, 10f, 50, t));
        // High MSPT triggers lag freeze
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 2", 40f, 80f, 50, t + 1_000L));
        // Post-lag cooldown (within 10s of lag spike) still suppressed
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 3", 40f, 10f, 50, t + 5_000L));
        assertTrue(bans.isEmpty());

        // Grace window suppresses ban points
        engine.grantPlayerGrace(id, 5_000L, t + 15_000L);
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 4", 40f, 10f, 50, t + 16_000L));
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 5", 40f, 10f, 50, t + 17_000L));
        assertTrue(bans.isEmpty());

        // After lag cooldown & grace expire, real hits count normally
        assertNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 6", 40f, 10f, 50, t + 30_000L));
        assertNotNull(engine.recordSignal(id, "Laggy", AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, "ore 7", 40f, 10f, 50, t + 60_000L));
        assertEquals(1, bans.size());
    }

    @Test
    void circuitBreakerTripsOnMassSpikeAndWaveQueuesNonHoneypotBans(@TempDir Path tempDir) {
        AutoBanConfig cfg = new AutoBanConfig();
        cfg.mode = "WAVE";
        cfg.waveMinDelayMs = 60_000L;
        cfg.waveMaxDelayMs = 60_000L;
        cfg.circuitBreakerMinPlayers = 3;
        cfg.circuitBreakerMaxPlayerFraction = 0.05;
        cfg.circuitBreakerFreezeMs = 300_000L;

        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        long t = 4_000_000L;
        // Player 1 hits physics threshold -> queued in WAVE (not immediately executed)
        UUID p1 = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            engine.recordSignal(p1, "P1", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 40f, 10f, 20, t + i * 5_000L);
        }
        assertEquals(0, bans.size());
        assertEquals(1, engine.status(t + 30_000L).pendingWaveBans());

        // Player 2 hits threshold
        UUID p2 = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            engine.recordSignal(p2, "P2", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 40f, 10f, 20, t + i * 5_000L);
        }
        // Player 3 trips breaker (3/20 = 15% >= 5%)
        UUID p3 = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            engine.recordSignal(p3, "P3", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 40f, 10f, 20, t + i * 5_000L);
        }
        assertTrue(engine.isCircuitBreakerTripped(t + 31_000L));
        // Due wave bans are paused while breaker is tripped
        assertEquals(0, engine.pollDueWaveBans(t + 120_000L));
        // Once breaker expires, queued wave bans execute
        assertEquals(2, engine.pollDueWaveBans(t + 400_000L));
        assertEquals(2, bans.size());
    }

    @Test
    void unbanClearsAllStateAndPersistedEvidenceWhileWaveSurvivesRelog(@TempDir Path tempDir) throws Exception {
        AutoBanConfig cfg = new AutoBanConfig();
        List<AutoBanEngine.BanDecision> bans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);

        UUID id = UUID.randomUUID();
        long t = 5_000_000L;

        // Trigger permanent ban
        engine.recordSignal(id, "Reformed", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 1", 40f, 10f, 50, t);
        assertNotNull(engine.recordSignal(id, "Reformed", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "hit 2", 40f, 10f, 50, t + 40_000L));
        assertTrue(engine.isKnownBanned(id));

        Path evidenceFile = tempDir.resolve("evidence").resolve("bans.jsonl");
        assertTrue(Files.readString(evidenceFile).contains(id.toString()));

        // Simulate unban + server restart -> reloaded engine recognizes knownBannedIds
        AutoBanEngine restarted = new AutoBanEngine(cfg, tempDir, s -> {}, bans::add);
        assertTrue(restarted.isKnownBanned(id));

        // Player rejoins after being unbanned -> everything wiped automatically
        assertTrue(restarted.onPlayerJoin(id, "Reformed"));
        assertFalse(restarted.isKnownBanned(id));
        assertFalse(Files.readString(evidenceFile).contains(id.toString()));

        // Single hit afterward must NOT ban them (proves counters & latch are completely reset)
        assertNull(restarted.recordSignal(id, "Reformed", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "fresh 1", 40f, 10f, 50, t + 100_000L));
        assertEquals(1, bans.size());

        // WAVE-queued player relogging before execution must NOT dodge their queued ban
        AutoBanConfig waveCfg = new AutoBanConfig();
        waveCfg.mode = "WAVE";
        waveCfg.waveMinDelayMs = 60_000L;
        waveCfg.waveMaxDelayMs = 60_000L;
        List<AutoBanEngine.BanDecision> waveBans = new ArrayList<>();
        AutoBanEngine waveEngine = new AutoBanEngine(waveCfg, tempDir, s -> {}, waveBans::add);

        UUID dodger = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            waveEngine.recordSignal(dodger, "Dodger", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 40f, 10f, 50, t + i * 5_000L);
        }
        assertFalse(waveEngine.onPlayerJoin(dodger, "Dodger"));
        assertEquals(1, waveEngine.status(t + 30_000L).pendingWaveBans());

        // Explicit /mlac clear removes even a pending wave ban
        assertTrue(waveEngine.clearPlayer(dodger));
        assertEquals(0, waveEngine.status(t + 30_000L).pendingWaveBans());
    }

    @Test
    void pendingWaveBanSurvivesServerRestartAndIsNotPurgedOnRejoin(@TempDir Path tempDir) throws Exception {
        AutoBanConfig waveCfg = new AutoBanConfig();
        waveCfg.mode = "WAVE";
        waveCfg.waveMinDelayMs = 60_000L;
        waveCfg.waveMaxDelayMs = 60_000L;

        List<AutoBanEngine.BanDecision> beforeBans = new ArrayList<>();
        AutoBanEngine engine = new AutoBanEngine(waveCfg, tempDir, s -> {}, beforeBans::add);

        UUID cheater = UUID.randomUUID();
        long t = 6_000_000L;
        for (int i = 0; i < 6; i++) {
            engine.recordSignal(cheater, "WaveCheater", AutoBanEngine.SignalType.PHYSICS, "fly " + i, 40f, 10f, 50, t + i * 5_000L);
        }
        assertEquals(0, beforeBans.size());
        assertEquals(1, engine.status(t + 30_000L).pendingWaveBans());
        assertFalse(engine.isKnownBanned(cheater));

        Path pendingFile = tempDir.resolve("evidence").resolve("pending_waves.jsonl");
        Path evidenceFile = tempDir.resolve("evidence").resolve("bans.jsonl");
        assertTrue(Files.isRegularFile(pendingFile));
        assertTrue(Files.readString(evidenceFile).contains("WAVE_PENDING"));

        // Simulate server restart
        List<AutoBanEngine.BanDecision> afterBans = new ArrayList<>();
        AutoBanEngine restarted = new AutoBanEngine(waveCfg, tempDir, s -> {}, afterBans::add);
        assertFalse(restarted.isKnownBanned(cheater), "Pending wave ban must not be treated as already executed");
        assertEquals(1, restarted.status(t + 30_000L).pendingWaveBans());

        // Rejoining before execution must NOT purge their pending wave ban or allow duplicate latching
        assertFalse(restarted.onPlayerJoin(cheater, "WaveCheater"));
        assertEquals(1, restarted.status(t + 35_000L).pendingWaveBans());
        assertNull(restarted.recordSignal(cheater, "WaveCheater", AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, "extra", 40f, 10f, 50, t + 40_000L));

        // Not due yet
        assertEquals(0, restarted.pollDueWaveBans(t + 50_000L));
        // Due -> executes, clears pending file, records EXECUTED, marks knownBannedIds
        assertEquals(1, restarted.pollDueWaveBans(t + 120_000L));
        assertEquals(1, afterBans.size());
        assertTrue(restarted.isKnownBanned(cheater));
        assertFalse(Files.exists(pendingFile));
        assertTrue(Files.readString(evidenceFile).contains("EXECUTED"));

        // After execution and unban, rejoin clears cleanly
        AutoBanEngine restartedAfterBan = new AutoBanEngine(waveCfg, tempDir, s -> {}, afterBans::add);
        assertTrue(restartedAfterBan.isKnownBanned(cheater));
        assertTrue(restartedAfterBan.onPlayerJoin(cheater, "WaveCheater"));
        assertFalse(restartedAfterBan.isKnownBanned(cheater));
    }
}
