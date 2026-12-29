package com.mlac.paper;

import com.mlac.core.AntiEspState;
import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.core.AutoBanConfig;
import com.mlac.core.PhysicsConfig;
import com.mlac.core.ScoringConfig;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * Loads Paper YAML config sections into shared core config objects.
 */
final class PaperConfigLoader {
    private PaperConfigLoader() {}

    static ScoringConfig loadScoring(FileConfiguration c) {
        ScoringConfig cfg = new ScoringConfig();
        cfg.inferenceStride = c.getInt("inference-stride", cfg.inferenceStride);
        cfg.inferenceThreads = c.getInt("inference-threads", cfg.inferenceThreads);
        cfg.queueCapacity = c.getInt("queue-capacity", cfg.queueCapacity);
        cfg.batchMaxSize = c.getInt("batch-max-size", cfg.batchMaxSize);
        cfg.batchWaitMs = c.getInt("batch-wait-ms", cfg.batchWaitMs);
        cfg.alertWindowProb = (float) c.getDouble("thresholds.alert-window-prob", cfg.alertWindowProb);
        cfg.alertAggScore = (float) c.getDouble("thresholds.alert-agg-score", cfg.alertAggScore);
        cfg.alertBufferThreshold = (float) c.getDouble("thresholds.alert-buffer", cfg.alertBufferThreshold);
        cfg.punishBufferThreshold = (float) c.getDouble("thresholds.punish-buffer", cfg.punishBufferThreshold);
        cfg.punishmentAction = c.getString("thresholds.punishment-action", cfg.punishmentAction);
        cfg.maxMsptGrace = (float) c.getDouble("safety.max-mspt-grace", cfg.maxMsptGrace);
        cfg.highPingMs = (float) c.getDouble("safety.high-ping-ms", cfg.highPingMs);
        cfg.highPingScoreScale = (float) c.getDouble("safety.high-ping-score-scale", cfg.highPingScoreScale);
        cfg.alertCooldownMs = c.getLong("safety.alert-cooldown-ms", cfg.alertCooldownMs);
        cfg.recentWindowCount = c.getInt("scoring.recent-window-count", cfg.recentWindowCount);
        cfg.cheatGrowThreshold = (float) c.getDouble("scoring.cheat-grow-threshold", cfg.cheatGrowThreshold);
        cfg.legitDecayThreshold = (float) c.getDouble("scoring.legit-decay-threshold", cfg.legitDecayThreshold);
        cfg.bufferGrowScale = (float) c.getDouble("scoring.buffer-grow-scale", cfg.bufferGrowScale);
        cfg.bufferDecayStep = (float) c.getDouble("scoring.buffer-decay-step", cfg.bufferDecayStep);
        cfg.burstTrackerEnabled = c.getBoolean("scoring.burst-tracker-enabled", cfg.burstTrackerEnabled);
        cfg.burstWindowProb = (float) c.getDouble("scoring.burst-window-prob", cfg.burstWindowProb);
        cfg.burstExtremeSingleProb = (float) c.getDouble("scoring.burst-extreme-single-prob", cfg.burstExtremeSingleProb);
        cfg.burstConsecutiveWindows = c.getInt("scoring.burst-consecutive-windows", cfg.burstConsecutiveWindows);
        cfg.burstMaxPingMs = (float) c.getDouble("scoring.burst-max-ping-ms", cfg.burstMaxPingMs);
        cfg.burstHardMaxPingMs = (float) c.getDouble("scoring.burst-hard-max-ping-ms", cfg.burstHardMaxPingMs);
        cfg.burstCooldownMs = c.getLong("scoring.burst-cooldown-ms", cfg.burstCooldownMs);
        cfg.burstWindowMs = c.getLong("scoring.burst-window-ms", cfg.burstWindowMs);
        cfg.burstCountRequired = c.getInt("scoring.burst-count-required", cfg.burstCountRequired);
        cfg.burstPointsRequired = c.getInt("scoring.burst-points-required", cfg.burstPointsRequired);
        return cfg;
    }

    static PhysicsConfig loadPhysics(FileConfiguration c) {
        PhysicsConfig pc = new PhysicsConfig();
        pc.enabled = c.getBoolean("physics.enabled", pc.enabled);
        pc.nofallEnabled = c.getBoolean("physics.nofall-enabled", pc.nofallEnabled);
        pc.nofallEnforceDamage = c.getBoolean("physics.nofall-enforce-damage", pc.nofallEnforceDamage);
        pc.flyEnabled = c.getBoolean("physics.fly-enabled", pc.flyEnabled);
        pc.enableSetback = c.getBoolean("physics.enable-setback", pc.enableSetback);
        pc.cancelViolations = c.getBoolean("physics.cancel-violations", pc.cancelViolations);
        pc.flyHoverMinAirTicks = c.getInt("physics.fly-hover-min-air-ticks", pc.flyHoverMinAirTicks);
        pc.flyHoverStreak = c.getInt("physics.fly-hover-streak", pc.flyHoverStreak);
        pc.flyAscendStreak = c.getInt("physics.fly-ascend-streak", pc.flyAscendStreak);
        pc.speedEnabled = c.getBoolean("physics.speed-enabled", pc.speedEnabled);
        pc.speedStreak = c.getInt("physics.speed-streak", pc.speedStreak);
        pc.timerEnabled = c.getBoolean("physics.timer-enabled", pc.timerEnabled);
        pc.maxMovePacketsPerSec = (float) c.getDouble("physics.max-move-packets-per-sec", pc.maxMovePacketsPerSec);
        pc.reachEnabled = c.getBoolean("physics.reach-enabled", pc.reachEnabled);
        pc.maxReach = (float) c.getDouble("physics.max-reach", pc.maxReach);
        pc.maxReachHighPing = (float) c.getDouble("physics.max-reach-high-ping", pc.maxReachHighPing);
        pc.hitboxEnabled = c.getBoolean("physics.hitbox-enabled", pc.hitboxEnabled);
        pc.hitboxMaxMiss = (float) c.getDouble("physics.hitbox-max-miss", pc.hitboxMaxMiss);
        pc.hitboxStreak = c.getInt("physics.hitbox-streak", pc.hitboxStreak);
        pc.noSlowEnabled = c.getBoolean("physics.noslow-enabled", pc.noSlowEnabled);
        pc.noSlowMinUseTicks = c.getInt("physics.noslow-min-use-ticks", pc.noSlowMinUseTicks);
        pc.noSlowStreak = c.getInt("physics.noslow-streak", pc.noSlowStreak);
        pc.velocityEnabled = c.getBoolean("physics.velocity-enabled", pc.velocityEnabled);
        pc.velocityMinExpectedH = c.getDouble("physics.velocity-min-expected-h", pc.velocityMinExpectedH);
        pc.velocityMinExpectedY = c.getDouble("physics.velocity-min-expected-y", pc.velocityMinExpectedY);
        pc.velocityMaxRatio = c.getDouble("physics.velocity-max-ratio", pc.velocityMaxRatio);
        pc.velocityStreak = c.getInt("physics.velocity-streak", pc.velocityStreak);
        pc.fastBreakEnabled = c.getBoolean("physics.fastbreak-enabled", pc.fastBreakEnabled);
        pc.minBreakRatio = (float) c.getDouble("physics.min-break-ratio", pc.minBreakRatio);
        pc.minExpectedBreakTicks = (float) c.getDouble("physics.min-expected-break-ticks", pc.minExpectedBreakTicks);
        pc.fastBreakStreak = c.getInt("physics.fastbreak-streak", pc.fastBreakStreak);
        pc.alertCooldownMs = c.getLong("physics.alert-cooldown-ms", pc.alertCooldownMs);
        pc.maxMsptGrace = (float) c.getDouble("physics.max-mspt-grace", pc.maxMsptGrace);
        return pc;
    }

    static AutoBanConfig loadAutoBan(FileConfiguration c) {
        AutoBanConfig ab = new AutoBanConfig();
        ab.enabled = c.getBoolean("auto-ban.enabled", ab.enabled);
        ab.mode = c.getString("auto-ban.mode", ab.mode);
        ab.maxMspt = (float) c.getDouble("auto-ban.max-mspt", ab.maxMspt);
        ab.postLagCooldownMs = c.getLong("auto-ban.post-lag-cooldown-ms", ab.postLagCooldownMs);
        ab.maxPingMs = (float) c.getDouble("auto-ban.max-ping-ms", ab.maxPingMs);
        ab.hardMaxPingMs = (float) c.getDouble("auto-ban.hard-max-ping-ms", ab.hardMaxPingMs);
        ab.highPingCooldownMultiplier = (float) c.getDouble("auto-ban.high-ping-cooldown-multiplier", ab.highPingCooldownMultiplier);
        ab.highPingHoneypotCooldownMs = c.getLong("auto-ban.high-ping-honeypot-cooldown-ms", ab.highPingHoneypotCooldownMs);
        ab.circuitBreakerEnabled = c.getBoolean("auto-ban.circuit-breaker-enabled", ab.circuitBreakerEnabled);
        ab.circuitBreakerWindowMs = c.getLong("auto-ban.circuit-breaker-window-ms", ab.circuitBreakerWindowMs);
        ab.circuitBreakerMinPlayers = c.getInt("auto-ban.circuit-breaker-min-players", ab.circuitBreakerMinPlayers);
        ab.circuitBreakerMaxPlayerFraction = c.getDouble("auto-ban.circuit-breaker-max-player-fraction", ab.circuitBreakerMaxPlayerFraction);
        ab.circuitBreakerFreezeMs = c.getLong("auto-ban.circuit-breaker-freeze-ms", ab.circuitBreakerFreezeMs);
        ab.honeypotEspAttacksRequired = c.getInt("auto-ban.honeypot-esp-attacks-required", ab.honeypotEspAttacksRequired);
        ab.honeypotOreHitsRequired = c.getInt("auto-ban.honeypot-ore-hits-required", ab.honeypotOreHitsRequired);
        ab.physicsSignalCooldownMs = c.getLong("auto-ban.physics-signal-cooldown-ms", ab.physicsSignalCooldownMs);
        ab.physicsPointsPerEvent = c.getInt("auto-ban.physics-points-per-event", ab.physicsPointsPerEvent);
        ab.consensusScoreRequired = c.getInt("auto-ban.consensus-score-required", ab.consensusScoreRequired);
        ab.mlPointsPerEvent = c.getInt("auto-ban.ml-points-per-event", ab.mlPointsPerEvent);
        ab.mlMaxPoints = c.getInt("auto-ban.ml-max-points", ab.mlMaxPoints);
        ab.mlSignalCooldownMs = c.getLong("auto-ban.ml-signal-cooldown-ms", ab.mlSignalCooldownMs);
        ab.specialistPointsPerEvent = c.getInt("auto-ban.specialist-points-per-event", ab.specialistPointsPerEvent);
        ab.specialistMaxPointsPerSource = c.getInt("auto-ban.specialist-max-points-per-source", ab.specialistMaxPointsPerSource);
        ab.specialistCooldownMs = c.getLong("auto-ban.specialist-cooldown-ms", ab.specialistCooldownMs);
        ab.sustainedSingleSourceEnabled = c.getBoolean("auto-ban.sustained-single-source-enabled", ab.sustainedSingleSourceEnabled);
        ab.sustainedMaxPingMs = (float) c.getDouble("auto-ban.sustained-max-ping-ms", ab.sustainedMaxPingMs);
        ab.sustainedHighPingMaxMs = (float) c.getDouble("auto-ban.sustained-high-ping-max-ms", ab.sustainedHighPingMaxMs);
        ab.sustainedHighPingExtraEvents = c.getInt("auto-ban.sustained-high-ping-extra-events", ab.sustainedHighPingExtraEvents);
        ab.sustainedMlEventsRequired = c.getInt("auto-ban.sustained-ml-events-required", ab.sustainedMlEventsRequired);
        ab.sustainedSpecialistEventsRequired = c.getInt("auto-ban.sustained-specialist-events-required", ab.sustainedSpecialistEventsRequired);
        ab.sustainedAttrSwapEventsRequired = c.getInt("auto-ban.sustained-attr-swap-events-required", ab.sustainedAttrSwapEventsRequired);
        ab.evidenceDecayMs = c.getLong("auto-ban.evidence-decay-ms", ab.evidenceDecayMs);
        ab.waveMinDelayMs = c.getLong("auto-ban.wave-min-delay-ms", ab.waveMinDelayMs);
        ab.waveMaxDelayMs = c.getLong("auto-ban.wave-max-delay-ms", ab.waveMaxDelayMs);
        ab.banMessage = c.getString("auto-ban.ban-message", ab.banMessage);
        return ab;
    }

    static AntiEspState loadAntiEsp(FileConfiguration c) {
        AntiEspState es = new AntiEspState();
        es.enabled = c.getBoolean("anti-esp.enabled", es.enabled);
        es.minDistance = c.getDouble("anti-esp.min-distance", es.minDistance);
        es.maxCheckDistance = c.getDouble("anti-esp.max-check-distance", es.maxCheckDistance);
        es.checkIntervalTicks = c.getInt("anti-esp.check-interval-ticks", es.checkIntervalTicks);
        es.hideConfirmStreak = c.getInt("anti-esp.hide-confirm-streak", es.hideConfirmStreak);
        es.maxRaycastsPerUpdate = c.getInt("anti-esp.max-raycasts-per-update", es.maxRaycastsPerUpdate);
        return es;
    }

    static AntiSeedCrackerConfig loadAntiSeedCracker(FileConfiguration c) {
        AntiSeedCrackerConfig asc = new AntiSeedCrackerConfig();
        asc.enabled = c.getBoolean("anti-seedcracker.enabled", asc.enabled);
        asc.randomizeFeatureSeeds = c.getBoolean("anti-seedcracker.randomize-feature-seeds", asc.randomizeFeatureSeeds);
        asc.randomizeStructureSeeds = c.getBoolean("anti-seedcracker.randomize-structure-seeds", asc.randomizeStructureSeeds);
        asc.randomizeSlimeChunkSeed = c.getBoolean("anti-seedcracker.randomize-slime-chunk-seed", asc.randomizeSlimeChunkSeed);
        return asc;
    }
}
