package com.mlac.core;

import java.util.Locale;

/**
 * Configuration for the evidence-tiered permanent Auto-Ban Engine.
 * Designed for huge servers with minimal/zero staff:
 * - Zero false positives via strict global & per-player safety gates.
 * - Multi-signal consensus required for non-honeypot permanent bans.
 * - Server-wide anomaly circuit breaker pauses all auto-bans automatically on spikes.
 */
public final class AutoBanConfig {
    public enum Mode {
        SHADOW, // Log evidence + "would ban", apply mitigation only (no bans)
        WAVE,   // Queue verified bans with a random delay before executing permanent bans
        BAN     // Execute permanent bans immediately once verified
    }

    public boolean enabled = true;
    // Default: BAN (permanent ban once evidence & safety gates are satisfied)
    public String mode = "BAN";

    // Global server-health safety gates (fail-closed: never ban during or right after lag)
    public float maxMspt = 65.0f;
    public long postLagCooldownMs = 10_000L;

    // Per-player network stability gate:
    // - <= maxPingMs: normal thresholds and cooldowns
    // - (maxPingMs, hardMaxPingMs]: half weight + longer cooldowns (harder, not impossible)
    // - > hardMaxPingMs or NaN: strictly suppressed (fail-closed)
    public float maxPingMs = 250.0f;
    public float hardMaxPingMs = 600.0f;
    public float highPingCooldownMultiplier = 2.0f;
    public long highPingHoneypotCooldownMs = 5_000L;

    // Server-wide anomaly circuit breaker (stops mass false bans from bugs/plugin conflicts)
    public boolean circuitBreakerEnabled = true;
    public long circuitBreakerWindowMs = 60_000L;
    public int circuitBreakerMinPlayers = 5;
    public double circuitBreakerMaxPlayerFraction = 0.02;
    public long circuitBreakerFreezeMs = 30 * 60_000L;

    // Tier 1: Honeypot mathematical / high-confidence proof (permanent ban)
    public int honeypotEspAttacksRequired = 2;
    public int honeypotOreHitsRequired = 2;

    // Tier 2: Multi-signal & physics consensus score (ML + specialists alone are each capped < 100, requiring corroboration)
    public int consensusScoreRequired = 100;
    public long physicsSignalCooldownMs = 4_000L;
    public int physicsPointsPerEvent = 25;
    public int mlPointsPerEvent = 50;
    public int mlMaxPoints = 50;
    public long mlSignalCooldownMs = 10_000L;
    public int specialistPointsPerEvent = 35;
    public int specialistMaxPointsPerSource = 50;
    public long specialistCooldownMs = 15_000L;

    // Tier 3: Sustained single-source escalation (prevents a cheater running one ML-only or
    // specialist hack forever from staying stuck at 50/100). Strict fail-closed gates apply:
    // healthy ping (<= sustainedMaxPingMs), healthy MSPT, and cooldown-separated repeats.
    // Under moderate ping (sustainedMaxPingMs..sustainedHighPingMaxMs), extra repeats are required
    // so 160-200ms fake-ping spoofers cannot stay immune forever while real lag gets extra headroom.
    public boolean sustainedSingleSourceEnabled = true;
    public float sustainedMaxPingMs = 150.0f;
    public float sustainedHighPingMaxMs = 250.0f;
    public int sustainedHighPingExtraEvents = 2;
    public int sustainedMlEventsRequired = 6;
    public int sustainedSpecialistEventsRequired = 5;
    public int sustainedAttrSwapEventsRequired = 5;

    // Evidence decays if a player has no further violations for this long
    public long evidenceDecayMs = 15 * 60_000L;

    // Optional delayed ban-wave window (used only when mode = WAVE)
    public long waveMinDelayMs = 10 * 60_000L;
    public long waveMaxDelayMs = 45 * 60_000L;

    // Permanent ban message shown to the banned player
    public String banMessage = "Permanently banned by anti-cheat (verified cheating).";

    public Mode resolvedMode() {
        if (mode == null) return Mode.BAN;
        return switch (mode.trim().toUpperCase(Locale.ROOT)) {
            case "SHADOW", "LOG", "OFF" -> Mode.SHADOW;
            case "WAVE", "DELAYED" -> Mode.WAVE;
            default -> Mode.BAN;
        };
    }
}
