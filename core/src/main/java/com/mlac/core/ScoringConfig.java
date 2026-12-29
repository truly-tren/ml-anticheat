package com.mlac.core;

/**
 * Multi-window aggregation + asymmetric suspicion buffer configuration.
 * Combines PowerAC's RotationScorer gating with AnGuard's decaying suspicion buffer
 * to achieve near-zero false positives under high ping and transient spikes.
 */
public final class ScoringConfig {
    // Inference stride (ticks between evaluations; 10 ticks = 0.5s for fast response)
    public int inferenceStride = 10;

    // Async worker pool scaling (for high player counts)
    public int inferenceThreads = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2));
    public int queueCapacity = 1024;
    // Dynamic batching settings (used by backends that report preferredBatchSize() > 1)
    public int batchMaxSize = 32;
    public int batchWaitMs = 0;

    // Alert and punishment thresholds on the aggregated score / buffer
    public float alertWindowProb = 0.85f;
    public float alertAggScore = 0.82f;
    public float alertBufferThreshold = 2.5f;
    public float punishBufferThreshold = 12.0f;

    // Alert-only by default on standalone ML (NONE | KICK | AUTOBAN)
    // AutoBanEngine handles multi-signal permanent banning safely.
    public String punishmentAction = "AUTOBAN";

    // Network & server safety grace thresholds (never false-flag during server lag)
    public float maxMsptGrace = 75.0f;
    public float highPingMs = 350.0f;
    public float highPingScoreScale = 0.90f;

    // Multi-window aggregator (PowerAC-inspired)
    public int recentWindowCount = 6;
    public float meanWeight = 0.40f;
    public float medianWeight = 0.60f;
    public float topFraction = 0.34f;
    public float suspiciousProb = 0.72f;
    public float ratioGate = 0.50f;
    public float topBoost = 0.35f;
    public float spreadPenalty = 0.12f;

    // Asymmetric suspicion buffer (AnGuard-inspired)
    public float cheatGrowThreshold = 0.78f;
    public float legitDecayThreshold = 0.45f;
    public float bufferGrowScale = 12.0f;
    public float bufferDecayStep = 0.50f;
    public float maxBuffer = 20.0f;

    // Alert cooldown (ms) to avoid alert spam
    public long alertCooldownMs = 2000L;

    // Slow-decay toggle-cheater burst tracker (catches ghost cheaters toggling ON ~2s / OFF ~10s
    // who bleed off the fast suspicion buffer between fights). Strictly fail-closed on ping/MSPT.
    public boolean burstTrackerEnabled = true;
    public float burstWindowProb = 0.94f;
    public float burstExtremeSingleProb = 0.992f;
    public int burstConsecutiveWindows = 2;
    public float burstMaxPingMs = 150.0f;
    public float burstHardMaxPingMs = 250.0f;
    public long burstCooldownMs = 8_000L;
    public long burstWindowMs = 10 * 60_000L;
    public int burstCountRequired = 2;
    public int burstPointsRequired = 4;

    public boolean isPunishEnabled() {
        if (punishmentAction == null) return false;
        return punishmentAction.equalsIgnoreCase("KICK")
            || punishmentAction.equalsIgnoreCase("BAN")
            || punishmentAction.equalsIgnoreCase("AUTOBAN");
    }
}
