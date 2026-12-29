package com.mlac.core;

import com.google.gson.Gson;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Evidence-tiered permanent Auto-Ban Engine with fail-closed safety gates:
 * <ul>
 *   <li>Server lag + post-lag cooldown freeze (no ban points while or right after MSPT spikes)</li>
 *   <li>Per-player ping & grace-window gate</li>
 *   <li>Server-wide anomaly circuit breaker (freezes auto-bans if too many players trigger at once)</li>
 *   <li>Multi-signal consensus (ML alone and each specialist alone are capped below ban threshold)</li>
 *   <li>One-shot punishment latch per player (never double-fires)</li>
 *   <li>Immutable JSONL evidence record written on every decision (BAN, WAVE, or SHADOW)</li>
 * </ul>
 */
public final class AutoBanEngine {
    public enum SignalType {
        HONEYPOT_ESP_ATTACK,
        HONEYPOT_ORE_HIT,
        HONEYPOT_ESP_STARE,
        PHYSICS,
        ML,
        BARITONE,
        XRAY_HEURISTIC,
        ATTRIBUTE_SWAP,
        SCAFFOLD,
        INVENTORY_MACRO
    }

    public record EvidenceEntry(
        SignalType type,
        String detail,
        float pingMs,
        float serverMspt,
        long timestampMs
    ) {}

    public record BanDecision(
        UUID playerId,
        String playerName,
        AutoBanConfig.Mode mode,
        String tier,
        String reason,
        long triggeredAtMs,
        long executeAtMs,
        float pingMs,
        float serverMspt,
        List<EvidenceEntry> evidence
    ) {}

    public record StatusSnapshot(
        boolean enabled,
        String mode,
        boolean circuitBreakerTripped,
        long totalBansTriggered,
        long totalBansExecuted,
        long totalSuppressedBySafety,
        int pendingWaveBans
    ) {}

    private static final int MAX_EVIDENCE_HISTORY = 24;
    private static final int MAX_CACHED_PLAYERS = 10_000;
    private static final String EVIDENCE_FILE = "bans.jsonl";
    private static final String PENDING_WAVES_FILE = "pending_waves.jsonl";

    private static final String STATUS_SHADOW = "SHADOW";
    private static final String STATUS_WAVE_PENDING = "WAVE_PENDING";
    private static final String STATUS_EXECUTED = "EXECUTED";

    private volatile AutoBanConfig config;
    private final Path dataDir;
    private final Consumer<String> logger;
    private final Consumer<BanDecision> executeBanCallback;
    private final Gson gson = new Gson();
    private final Object evidenceLock = new Object();
    private final Object breakerLock = new Object();

    private final ConcurrentHashMap<UUID, PlayerEvidence> players = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<BanDecision> pendingWaveBans = new ConcurrentLinkedQueue<>();
    // UUIDs whose permanent ban was actually executed (reloaded from evidence/bans.jsonl on startup)
    private final Set<UUID> knownBannedIds = ConcurrentHashMap.newKeySet();

    private volatile long lastLagSpikeMs = -1_000_000_000L;
    private volatile long circuitBreakerUntilMs = -1L;
    private final Deque<TriggerMark> recentTriggers = new ArrayDeque<>();

    private final AtomicLong totalBansTriggered = new AtomicLong();
    private final AtomicLong totalBansExecuted = new AtomicLong();
    private final AtomicLong totalSuppressedBySafety = new AtomicLong();

    private record TriggerMark(long timestampMs, UUID playerId) {}

    private static final class PlayerEvidence {
        boolean bannedLatched = false;
        long graceUntilMs = 0L;
        long lastActivityMs = 0L;

        int espAttackHalfUnits = 0;
        long lastEspAttackMs = -1_000_000_000L;
        int oreHitHalfUnits = 0;
        long lastOreHitMs = -1_000_000_000L;

        int physicsPoints = 0;
        long lastPhysicsMs = -1_000_000_000L;

        int mlPoints = 0;
        long lastMlMs = -1_000_000_000L;

        int baritonePoints = 0;
        long lastBaritoneMs = -1_000_000_000L;

        int xrayPoints = 0;
        long lastXrayMs = -1_000_000_000L;

        int espStarePoints = 0;
        long lastEspStareMs = -1_000_000_000L;

        int attrSwapPoints = 0;
        long lastAttrSwapMs = -1_000_000_000L;

        int scaffoldPoints = 0;
        long lastScaffoldMs = -1_000_000_000L;

        int inventoryMacroPoints = 0;
        long lastInventoryMacroMs = -1_000_000_000L;

        // Tier 3 sustained single-source counters (only incremented under healthy ping & MSPT)
        int mlSustainedCount = 0;
        int baritoneSustainedCount = 0;
        int xraySustainedCount = 0;
        int espStareSustainedCount = 0;
        int attrSwapSustainedCount = 0;
        int scaffoldSustainedCount = 0;
        int inventoryMacroSustainedCount = 0;

        final Deque<EvidenceEntry> history = new ArrayDeque<>(MAX_EVIDENCE_HISTORY);

        void decayIfStale(long nowMs, long decayMs) {
            if (decayMs > 0 && lastActivityMs > 0 && (nowMs - lastActivityMs) > decayMs) {
                espAttackHalfUnits = 0;
                oreHitHalfUnits = 0;
                physicsPoints = 0;
                mlPoints = 0;
                baritonePoints = 0;
                xrayPoints = 0;
                espStarePoints = 0;
                attrSwapPoints = 0;
                scaffoldPoints = 0;
                inventoryMacroPoints = 0;
                mlSustainedCount = 0;
                baritoneSustainedCount = 0;
                xraySustainedCount = 0;
                espStareSustainedCount = 0;
                attrSwapSustainedCount = 0;
                scaffoldSustainedCount = 0;
                inventoryMacroSustainedCount = 0;
                history.clear();
            }
        }

        void addHistory(EvidenceEntry entry) {
            if (history.size() >= MAX_EVIDENCE_HISTORY) {
                history.removeFirst();
            }
            history.addLast(entry);
            lastActivityMs = entry.timestampMs();
        }

        int consensusScore() {
            return physicsPoints + mlPoints + baritonePoints + xrayPoints + espStarePoints
                + attrSwapPoints + scaffoldPoints + inventoryMacroPoints;
        }

        boolean isEmpty() {
            return !bannedLatched
                && espAttackHalfUnits == 0
                && oreHitHalfUnits == 0
                && physicsPoints == 0
                && mlPoints == 0
                && baritonePoints == 0
                && xrayPoints == 0
                && espStarePoints == 0
                && attrSwapPoints == 0
                && scaffoldPoints == 0
                && inventoryMacroPoints == 0
                && mlSustainedCount == 0
                && baritoneSustainedCount == 0
                && xraySustainedCount == 0
                && espStareSustainedCount == 0
                && attrSwapSustainedCount == 0
                && scaffoldSustainedCount == 0
                && inventoryMacroSustainedCount == 0
                && history.isEmpty();
        }
    }

    public AutoBanEngine(
        AutoBanConfig config,
        Path dataDir,
        Consumer<String> logger,
        Consumer<BanDecision> executeBanCallback
    ) {
        this.config = config;
        this.dataDir = dataDir;
        this.logger = logger;
        this.executeBanCallback = executeBanCallback;
        loadKnownBannedIds();
        loadPendingWaveBans();
    }

    public AutoBanConfig getConfig() {
        return config;
    }

    public void setConfig(AutoBanConfig config) {
        this.config = config;
    }

    public void observeServerMspt(float serverMspt, long nowMs) {
        if (serverMspt > config.maxMspt) {
            lastLagSpikeMs = Math.max(lastLagSpikeMs, nowMs);
        }
    }

    public void grantPlayerGrace(UUID playerId, long durationMs, long nowMs) {
        if (playerId == null || durationMs <= 0) return;
        PlayerEvidence pe = players.computeIfAbsent(playerId, k -> new PlayerEvidence());
        synchronized (pe) {
            pe.graceUntilMs = Math.max(pe.graceUntilMs, nowMs + durationMs);
        }
    }

    public void removePlayer(UUID playerId) {
        if (playerId == null) return;
        long nowMs = System.currentTimeMillis();
        long decayMs = config.evidenceDecayMs;
        PlayerEvidence pe = players.get(playerId);
        if (pe != null) {
            synchronized (pe) {
                pe.decayIfStale(nowMs, decayMs);
                if (pe.isEmpty()) {
                    players.remove(playerId, pe);
                }
            }
        }
        evictStaleIfOverCapacity(nowMs, decayMs);
    }

    public void evictStaleEvidence(long nowMs) {
        long decayMs = config.evidenceDecayMs;
        for (var entry : players.entrySet()) {
            PlayerEvidence pe = entry.getValue();
            synchronized (pe) {
                pe.decayIfStale(nowMs, decayMs);
                if (pe.isEmpty()) {
                    players.remove(entry.getKey(), pe);
                }
            }
        }
    }

    private void evictStaleIfOverCapacity(long nowMs, long decayMs) {
        if (players.size() <= MAX_CACHED_PLAYERS) return;
        for (var entry : players.entrySet()) {
            PlayerEvidence pe = entry.getValue();
            synchronized (pe) {
                pe.decayIfStale(nowMs, decayMs);
                if (pe.isEmpty()) {
                    players.remove(entry.getKey(), pe);
                }
            }
        }
        // If still above cap (e.g., bot flood), evict oldest non-latched entries
        while (players.size() > MAX_CACHED_PLAYERS) {
            UUID oldestId = null;
            PlayerEvidence oldestPe = null;
            long oldestTs = Long.MAX_VALUE;
            for (var entry : players.entrySet()) {
                PlayerEvidence pe = entry.getValue();
                synchronized (pe) {
                    if (!pe.bannedLatched && pe.lastActivityMs < oldestTs) {
                        oldestTs = pe.lastActivityMs;
                        oldestId = entry.getKey();
                        oldestPe = pe;
                    }
                }
            }
            if (oldestId == null) break;
            players.remove(oldestId, oldestPe);
        }
    }

    /**
     * Called when a player joins the server.
     * - If the player was previously permanently banned (and therefore has now been unbanned),
     *   clears all in-memory state, pending wave bans, circuit-breaker marks, and persisted evidence.
     * - Otherwise retains non-stale accumulated evidence (within {@code evidenceDecayMs}) so
     *   cheaters cannot wipe honeypot hits or consensus points simply by relogging.
     * - Keeps one-shot ban latch if a WAVE ban is still queued awaiting execution.
     *
     * @return true if the player was previously banned and has now been fully cleared
     */
    public boolean onPlayerJoin(UUID playerId, String playerName) {
        if (playerId == null) return false;
        if (knownBannedIds.remove(playerId)) {
            players.remove(playerId);
            removePendingAndBreakerMarks(playerId);
            purgeEvidenceRecords(playerId);
            logger.accept(
                "[MLAC] Cleared all anti-cheat state and evidence for unbanned player "
                    + (playerName != null ? playerName : playerId) + " (" + playerId + ")."
            );
            return true;
        }
        long nowMs = System.currentTimeMillis();
        PlayerEvidence existing = players.get(playerId);
        if (existing != null) {
            synchronized (existing) {
                existing.decayIfStale(nowMs, config.evidenceDecayMs);
                if (existing.isEmpty()) {
                    players.remove(playerId, existing);
                }
            }
        }
        // Keep one-shot ban latch if this player still has a queued WAVE ban awaiting execution
        for (BanDecision bd : pendingWaveBans) {
            if (playerId.equals(bd.playerId())) {
                PlayerEvidence pe = players.computeIfAbsent(playerId, k -> new PlayerEvidence());
                synchronized (pe) {
                    pe.bannedLatched = true;
                }
                break;
            }
        }
        return false;
    }

    /**
     * Unconditionally clears every trace of a player (in-memory evidence, ban latch,
     * queued wave bans, circuit-breaker marks, known-banned tracking, and persisted evidence).
     */
    public boolean clearPlayer(UUID playerId) {
        if (playerId == null) return false;
        boolean hadState = players.remove(playerId) != null;
        boolean hadKnownBan = knownBannedIds.remove(playerId);
        boolean hadPending = removePendingAndBreakerMarks(playerId);
        boolean purgedFile = purgeEvidenceRecords(playerId);
        return hadState || hadKnownBan || hadPending || purgedFile;
    }

    public boolean isKnownBanned(UUID playerId) {
        return playerId != null && knownBannedIds.contains(playerId);
    }

    private boolean removePendingAndBreakerMarks(UUID playerId) {
        boolean removedPending = pendingWaveBans.removeIf(bd -> playerId.equals(bd.playerId()));
        if (removedPending) {
            savePendingWaveBans();
        }
        synchronized (breakerLock) {
            recentTriggers.removeIf(tm -> playerId.equals(tm.playerId()));
        }
        return removedPending;
    }

    /**
     * Record a verified signal and return a BanDecision if the player now meets permanent-ban criteria.
     * Safe to call from any thread (main server thread or async ML workers).
     */
    public BanDecision recordSignal(
        UUID playerId,
        String playerName,
        SignalType type,
        String detail,
        float pingMs,
        float serverMspt,
        int onlinePlayerCount,
        long nowMs
    ) {
        AutoBanConfig cfg = this.config;
        if (!cfg.enabled || playerId == null || type == null) {
            return null;
        }

        observeServerMspt(serverMspt, nowMs);

        // Fail-closed global lag gate (includes post-lag packet-burst cooldown)
        if (serverMspt > cfg.maxMspt || (nowMs - lastLagSpikeMs) < cfg.postLagCooldownMs) {
            totalSuppressedBySafety.incrementAndGet();
            return null;
        }

        // Fail-closed circuit breaker
        if (isCircuitBreakerTripped(nowMs)) {
            totalSuppressedBySafety.incrementAndGet();
            return null;
        }

        // Fail-closed per-player ping gate:
        // - NaN or > hardMaxPingMs: strictly suppressed
        // - (maxPingMs, hardMaxPingMs]: half weight + longer cooldowns (harder, not impossible)
        float hardCap = Math.max(cfg.maxPingMs, cfg.hardMaxPingMs);
        if (Float.isNaN(pingMs) || pingMs > hardCap) {
            totalSuppressedBySafety.incrementAndGet();
            return null;
        }
        boolean highPing = pingMs > cfg.maxPingMs;
        int unitWeight = highPing ? 1 : 2;
        float cdMult = highPing ? Math.max(1.0f, cfg.highPingCooldownMultiplier) : 1.0f;
        int physPts = highPing ? Math.max(1, cfg.physicsPointsPerEvent / 2) : cfg.physicsPointsPerEvent;
        int mlPts = highPing ? Math.max(1, cfg.mlPointsPerEvent / 2) : cfg.mlPointsPerEvent;
        int specPts = highPing ? Math.max(1, cfg.specialistPointsPerEvent / 2) : cfg.specialistPointsPerEvent;

        PlayerEvidence pe = players.computeIfAbsent(playerId, k -> new PlayerEvidence());
        BanDecision decision = null;

        synchronized (pe) {
            if (pe.bannedLatched) {
                return null;
            }
            if (nowMs < pe.graceUntilMs) {
                totalSuppressedBySafety.incrementAndGet();
                return null;
            }

            pe.decayIfStale(nowMs, cfg.evidenceDecayMs);

            boolean sustainedEligiblePing = !highPing && pingMs <= cfg.sustainedHighPingMaxMs;
            int sustainedExtra = (!highPing && pingMs > cfg.sustainedMaxPingMs) ? Math.max(0, cfg.sustainedHighPingExtraEvents) : 0;
            boolean counted = switch (type) {
                case HONEYPOT_ESP_ATTACK -> {
                    if (highPing && (nowMs - pe.lastEspAttackMs) < cfg.highPingHoneypotCooldownMs) yield false;
                    pe.lastEspAttackMs = nowMs;
                    pe.espAttackHalfUnits += unitWeight;
                    yield true;
                }
                case HONEYPOT_ORE_HIT -> {
                    if (highPing && (nowMs - pe.lastOreHitMs) < cfg.highPingHoneypotCooldownMs) yield false;
                    pe.lastOreHitMs = nowMs;
                    pe.oreHitHalfUnits += unitWeight;
                    yield true;
                }
                case PHYSICS -> {
                    long cd = (long) Math.ceil(cfg.physicsSignalCooldownMs * cdMult);
                    if ((nowMs - pe.lastPhysicsMs) < cd) yield false;
                    pe.lastPhysicsMs = nowMs;
                    pe.physicsPoints += physPts;
                    yield true;
                }
                case ML -> {
                    long cd = (long) Math.ceil(cfg.mlSignalCooldownMs * cdMult);
                    if ((nowMs - pe.lastMlMs) < cd) yield false;
                    pe.lastMlMs = nowMs;
                    pe.mlPoints = Math.min(cfg.mlMaxPoints, pe.mlPoints + mlPts);
                    if (sustainedEligiblePing) pe.mlSustainedCount++;
                    yield true;
                }
                case BARITONE -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastBaritoneMs) < cd) yield false;
                    pe.lastBaritoneMs = nowMs;
                    pe.baritonePoints = Math.min(cfg.specialistMaxPointsPerSource, pe.baritonePoints + specPts);
                    if (sustainedEligiblePing) pe.baritoneSustainedCount++;
                    yield true;
                }
                case XRAY_HEURISTIC -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastXrayMs) < cd) yield false;
                    pe.lastXrayMs = nowMs;
                    pe.xrayPoints = Math.min(cfg.specialistMaxPointsPerSource, pe.xrayPoints + specPts);
                    if (sustainedEligiblePing) pe.xraySustainedCount++;
                    yield true;
                }
                case HONEYPOT_ESP_STARE -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastEspStareMs) < cd) yield false;
                    pe.lastEspStareMs = nowMs;
                    pe.espStarePoints = Math.min(cfg.specialistMaxPointsPerSource, pe.espStarePoints + specPts);
                    if (sustainedEligiblePing) pe.espStareSustainedCount++;
                    yield true;
                }
                case ATTRIBUTE_SWAP -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastAttrSwapMs) < cd) yield false;
                    pe.lastAttrSwapMs = nowMs;
                    pe.attrSwapPoints = Math.min(cfg.specialistMaxPointsPerSource, pe.attrSwapPoints + specPts);
                    if (sustainedEligiblePing) pe.attrSwapSustainedCount++;
                    yield true;
                }
                case SCAFFOLD -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastScaffoldMs) < cd) yield false;
                    pe.lastScaffoldMs = nowMs;
                    pe.scaffoldPoints = Math.min(cfg.specialistMaxPointsPerSource, pe.scaffoldPoints + specPts);
                    if (sustainedEligiblePing) pe.scaffoldSustainedCount++;
                    yield true;
                }
                case INVENTORY_MACRO -> {
                    long cd = (long) Math.ceil(cfg.specialistCooldownMs * cdMult);
                    if ((nowMs - pe.lastInventoryMacroMs) < cd) yield false;
                    pe.lastInventoryMacroMs = nowMs;
                    pe.inventoryMacroPoints = Math.min(cfg.specialistMaxPointsPerSource, pe.inventoryMacroPoints + specPts);
                    if (sustainedEligiblePing) pe.inventoryMacroSustainedCount++;
                    yield true;
                }
            };

            if (!counted) {
                return null;
            }

            pe.addHistory(new EvidenceEntry(type, detail != null ? detail : type.name(), pingMs, serverMspt, nowMs));

            String tier = null;
            String reason = null;
            int espReqUnits = Math.max(1, cfg.honeypotEspAttacksRequired) * 2;
            int oreReqUnits = Math.max(1, cfg.honeypotOreHitsRequired) * 2;
            if (pe.espAttackHalfUnits >= espReqUnits) {
                tier = "TIER1_HONEYPOT_ESP";
                reason = "Confirmed hidden ESP/KillAura bait attacks (" + formatHalfUnits(pe.espAttackHalfUnits) + ")";
            } else if (pe.oreHitHalfUnits >= oreReqUnits) {
                tier = "TIER1_HONEYPOT_ORE";
                reason = "Confirmed buried X-Ray bait ore hits (" + formatHalfUnits(pe.oreHitHalfUnits) + ")";
            } else {
                int score = pe.consensusScore();
                if (score >= Math.max(1, cfg.consensusScoreRequired)) {
                    tier = "TIER2_CONSENSUS";
                    reason = String.format(
                        Locale.ROOT,
                        "Consensus score %d/%d (physics=%d, ml=%d, baritone=%d, xray=%d, espStare=%d, attrSwap=%d, scaffold=%d, invMacro=%d)",
                        score, cfg.consensusScoreRequired,
                        pe.physicsPoints,
                        pe.mlPoints, pe.baritonePoints, pe.xrayPoints, pe.espStarePoints,
                        pe.attrSwapPoints, pe.scaffoldPoints, pe.inventoryMacroPoints
                    );
                }
            }

            if (tier == null && cfg.sustainedSingleSourceEnabled && sustainedEligiblePing) {
                int mlReq = Math.max(2, cfg.sustainedMlEventsRequired) + sustainedExtra;
                int specReq = Math.max(2, cfg.sustainedSpecialistEventsRequired) + sustainedExtra;
                int swapReq = Math.max(2, cfg.sustainedAttrSwapEventsRequired) + sustainedExtra;
                if (pe.mlSustainedCount >= mlReq) {
                    tier = "TIER3_SUSTAINED_ML";
                    reason = "Sustained high-confidence ML detections (" + pe.mlSustainedCount + "/" + mlReq + ")";
                } else if (pe.baritoneSustainedCount >= specReq) {
                    tier = "TIER3_SUSTAINED_BARITONE";
                    reason = "Sustained Baritone/pathing detections (" + pe.baritoneSustainedCount + "/" + specReq + ")";
                } else if (pe.xraySustainedCount >= specReq) {
                    tier = "TIER3_SUSTAINED_XRAY";
                    reason = "Sustained hidden-vein X-Ray detections (" + pe.xraySustainedCount + "/" + specReq + ")";
                } else if (pe.espStareSustainedCount >= specReq) {
                    tier = "TIER3_SUSTAINED_ESP_STARE";
                    reason = "Sustained through-wall bait tracking (" + pe.espStareSustainedCount + "/" + specReq + ")";
                } else if (pe.attrSwapSustainedCount >= swapReq) {
                    tier = "TIER3_SUSTAINED_ATTR_SWAP";
                    reason = "Sustained automated attribute-swap detections (" + pe.attrSwapSustainedCount + "/" + swapReq + ")";
                } else if (pe.scaffoldSustainedCount >= specReq) {
                    tier = "TIER3_SUSTAINED_SCAFFOLD";
                    reason = "Sustained Scaffold/bridging detections (" + pe.scaffoldSustainedCount + "/" + specReq + ")";
                } else if (pe.inventoryMacroSustainedCount >= specReq) {
                    tier = "TIER3_SUSTAINED_INVENTORY_MACRO";
                    reason = "Sustained inventory automation detections (" + pe.inventoryMacroSustainedCount + "/" + specReq + ")";
                }
            }

            if (tier == null) {
                return null;
            }

            // Check circuit breaker BEFORE latching/executing this ban
            if (cfg.circuitBreakerEnabled && checkAndMaybeTripBreaker(playerId, onlinePlayerCount, nowMs, cfg)) {
                totalSuppressedBySafety.incrementAndGet();
                return null;
            }

            // One-shot latch so this player can never trigger duplicate ban actions
            pe.bannedLatched = true;
            AutoBanConfig.Mode mode = cfg.resolvedMode();
            long executeAtMs = nowMs;
            if (mode == AutoBanConfig.Mode.WAVE && !tier.startsWith("TIER1_")) {
                long minD = Math.max(0L, cfg.waveMinDelayMs);
                long maxD = Math.max(minD, cfg.waveMaxDelayMs);
                long delay = maxD > minD ? ThreadLocalRandom.current().nextLong(minD, maxD + 1L) : minD;
                executeAtMs = nowMs + delay;
            }

            decision = new BanDecision(
                playerId,
                playerName != null ? playerName : playerId.toString(),
                mode,
                tier,
                reason,
                nowMs,
                executeAtMs,
                pingMs,
                serverMspt,
                List.copyOf(pe.history)
            );
        }

        totalBansTriggered.incrementAndGet();

        switch (decision.mode()) {
            case SHADOW -> {
                writeEvidenceRecord(decision, STATUS_SHADOW);
                logger.accept(
                    "[MLAC] [AUTO-BAN SHADOW] Would permanently ban " + decision.playerName()
                        + " [" + decision.tier() + "]: " + decision.reason()
                );
            }
            case WAVE -> {
                if (decision.executeAtMs() <= nowMs) {
                    writeEvidenceRecord(decision, STATUS_EXECUTED);
                    markExecutedAndCallback(decision);
                } else {
                    pendingWaveBans.add(decision);
                    savePendingWaveBans();
                    writeEvidenceRecord(decision, STATUS_WAVE_PENDING);
                    long delayMin = Math.max(1L, (decision.executeAtMs() - nowMs) / 60_000L);
                    logger.accept(
                        "[MLAC] [AUTO-BAN WAVE] Queued permanent ban for " + decision.playerName()
                            + " in ~" + delayMin + "m [" + decision.tier() + "]: " + decision.reason()
                    );
                }
            }
            case BAN -> {
                writeEvidenceRecord(decision, STATUS_EXECUTED);
                markExecutedAndCallback(decision);
            }
        }

        return decision;
    }

    private void markExecutedAndCallback(BanDecision decision) {
        knownBannedIds.add(decision.playerId());
        totalBansExecuted.incrementAndGet();
        executeBanCallback.accept(decision);
    }

    /**
     * Execute any queued WAVE permanent bans whose scheduled time has arrived.
     * Call periodically from the main server thread.
     */
    public int pollDueWaveBans(long nowMs) {
        if (pendingWaveBans.isEmpty()) return 0;
        if (isCircuitBreakerTripped(nowMs)) return 0;

        int executed = 0;
        List<BanDecision> due = null;
        Iterator<BanDecision> it = pendingWaveBans.iterator();
        while (it.hasNext()) {
            BanDecision bd = it.next();
            if (nowMs >= bd.executeAtMs()) {
                it.remove();
                if (due == null) due = new ArrayList<>();
                due.add(bd);
            }
        }
        if (due != null) {
            savePendingWaveBans();
            for (BanDecision bd : due) {
                writeEvidenceRecord(bd, STATUS_EXECUTED);
                markExecutedAndCallback(bd);
                executed++;
            }
        }
        return executed;
    }

    public boolean isCircuitBreakerTripped(long nowMs) {
        return nowMs < circuitBreakerUntilMs;
    }

    private boolean checkAndMaybeTripBreaker(UUID triggeringPlayer, int onlinePlayerCount, long nowMs, AutoBanConfig cfg) {
        synchronized (breakerLock) {
            long cutoff = nowMs - Math.max(1_000L, cfg.circuitBreakerWindowMs);
            while (!recentTriggers.isEmpty() && recentTriggers.peekFirst().timestampMs() < cutoff) {
                recentTriggers.removeFirst();
            }
            recentTriggers.addLast(new TriggerMark(nowMs, triggeringPlayer));

            Set<UUID> uniquePlayers = new HashSet<>(recentTriggers.size() * 2 + 1);
            for (TriggerMark tm : recentTriggers) {
                uniquePlayers.add(tm.playerId());
            }
            int distinct = uniquePlayers.size();
            int safeOnline = Math.max(1, onlinePlayerCount);
            double fraction = (double) distinct / safeOnline;

            if (distinct >= cfg.circuitBreakerMinPlayers && fraction >= cfg.circuitBreakerMaxPlayerFraction) {
                circuitBreakerUntilMs = nowMs + Math.max(1_000L, cfg.circuitBreakerFreezeMs);
                recentTriggers.clear();
                logger.accept(String.format(
                    Locale.ROOT,
                    "[MLAC] [CIRCUIT-BREAKER] TRIPPED! %d/%d players (%.1f%%) hit ban threshold within %ds. Freezing auto-bans for %dm.",
                    distinct, safeOnline, fraction * 100.0,
                    cfg.circuitBreakerWindowMs / 1000L,
                    cfg.circuitBreakerFreezeMs / 60_000L
                ));
                return true;
            }
            return false;
        }
    }

    private void loadKnownBannedIds() {
        if (dataDir == null) return;
        Path file = dataDir.resolve("evidence").resolve(EVIDENCE_FILE);
        if (!Files.isRegularFile(file)) return;
        synchronized (evidenceLock) {
            try {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> obj = gson.fromJson(line, Map.class);
                    if (obj == null) continue;
                    if (!isExecutedRecord(obj)) continue;
                    Object idObj = obj.get("playerId");
                    if (idObj instanceof String s) {
                        try {
                            knownBannedIds.add(UUID.fromString(s));
                        } catch (IllegalArgumentException ignored) {}
                    }
                }
            } catch (Exception e) {
                logger.accept("[MLAC] Failed to load known banned IDs: " + e.getMessage());
            }
        }
    }

    private static boolean isExecutedRecord(Map<String, Object> obj) {
        Object statusObj = obj.get("status");
        if (statusObj instanceof String status) {
            return STATUS_EXECUTED.equals(status);
        }
        // Backwards compatibility with older bans.jsonl rows lacking a status field
        Object modeObj = obj.get("mode");
        if ("SHADOW".equals(modeObj)) return false;
        if ("BAN".equals(modeObj)) return true;
        if ("WAVE".equals(modeObj)) {
            Object tierObj = obj.get("tier");
            return tierObj instanceof String tier && tier.startsWith("TIER1_");
        }
        return false;
    }

    private void loadPendingWaveBans() {
        if (dataDir == null) return;
        Path file = dataDir.resolve("evidence").resolve(PENDING_WAVES_FILE);
        if (!Files.isRegularFile(file)) return;
        Set<UUID> seen = ConcurrentHashMap.newKeySet();
        int loaded = 0;
        synchronized (evidenceLock) {
            try {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    BanDecision bd = gson.fromJson(line, BanDecision.class);
                    if (bd == null || bd.playerId() == null) continue;
                    if (knownBannedIds.contains(bd.playerId())) continue;
                    if (!seen.add(bd.playerId())) continue;
                    pendingWaveBans.add(bd);
                    PlayerEvidence pe = players.computeIfAbsent(bd.playerId(), k -> new PlayerEvidence());
                    synchronized (pe) {
                        pe.bannedLatched = true;
                    }
                    loaded++;
                }
            } catch (Exception e) {
                logger.accept("[MLAC] Failed to load pending wave bans: " + e.getMessage());
            }
        }
        if (loaded > 0) {
            logger.accept("[MLAC] Reloaded " + loaded + " pending WAVE ban(s) from disk.");
        }
    }

    private void savePendingWaveBans() {
        if (dataDir == null) return;
        synchronized (evidenceLock) {
            try {
                Path dir = dataDir.resolve("evidence");
                Path file = dir.resolve(PENDING_WAVES_FILE);
                if (pendingWaveBans.isEmpty()) {
                    Files.deleteIfExists(file);
                    return;
                }
                Files.createDirectories(dir);
                Path tmp = dir.resolve(PENDING_WAVES_FILE + ".tmp");
                try (BufferedWriter bw = Files.newBufferedWriter(
                    tmp, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING
                )) {
                    for (BanDecision bd : pendingWaveBans) {
                        bw.write(gson.toJson(bd));
                        bw.newLine();
                    }
                }
                atomicReplace(tmp, file);
            } catch (IOException e) {
                logger.accept("[MLAC] Failed to persist pending wave bans: " + e.getMessage());
            }
        }
    }

    private boolean purgeEvidenceRecords(UUID playerId) {
        if (dataDir == null || playerId == null) return false;
        Path dir = dataDir.resolve("evidence");
        Path file = dir.resolve(EVIDENCE_FILE);
        if (!Files.isRegularFile(file)) return false;
        String target = playerId.toString();
        synchronized (evidenceLock) {
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                List<String> kept = new ArrayList<>(lines.size());
                boolean removedAny = false;
                for (String line : lines) {
                    if (line.isBlank()) continue;
                    boolean match = false;
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> obj = gson.fromJson(line, Map.class);
                        if (obj != null && target.equals(obj.get("playerId"))) {
                            match = true;
                        }
                    } catch (Exception ignored) {}
                    if (match) {
                        removedAny = true;
                    } else {
                        kept.add(line);
                    }
                }
                if (removedAny) {
                    Path tmp = dir.resolve(EVIDENCE_FILE + ".tmp");
                    try (BufferedWriter bw = Files.newBufferedWriter(
                        tmp, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING
                    )) {
                        for (String line : kept) {
                            bw.write(line);
                            bw.newLine();
                        }
                    }
                    atomicReplace(tmp, file);
                }
                return removedAny;
            } catch (IOException e) {
                logger.accept("[MLAC] Failed to purge evidence for " + playerId + ": " + e.getMessage());
                return false;
            }
        }
    }

    private static void atomicReplace(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void writeEvidenceRecord(BanDecision decision, String status) {
        if (dataDir == null) return;
        try {
            Path dir = dataDir.resolve("evidence");
            Files.createDirectories(dir);
            Path file = dir.resolve(EVIDENCE_FILE);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", status);
            row.put("playerId", decision.playerId().toString());
            row.put("playerName", decision.playerName());
            row.put("mode", decision.mode().name());
            row.put("tier", decision.tier());
            row.put("reason", decision.reason());
            row.put("triggeredAtMs", decision.triggeredAtMs());
            row.put("executeAtMs", decision.executeAtMs());
            row.put("pingMs", decision.pingMs());
            row.put("serverMspt", decision.serverMspt());
            row.put("evidence", decision.evidence());
            String line = gson.toJson(row);
            synchronized (evidenceLock) {
                try (BufferedWriter bw = Files.newBufferedWriter(
                    file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND
                )) {
                    bw.write(line);
                    bw.newLine();
                }
            }
        } catch (IOException e) {
            logger.accept("[MLAC] Failed to write ban evidence: " + e.getMessage());
        }
    }

    public StatusSnapshot status(long nowMs) {
        AutoBanConfig cfg = this.config;
        return new StatusSnapshot(
            cfg.enabled,
            cfg.resolvedMode().name(),
            isCircuitBreakerTripped(nowMs),
            totalBansTriggered.get(),
            totalBansExecuted.get(),
            totalSuppressedBySafety.get(),
            pendingWaveBans.size()
        );
    }

    public String summarizePlayer(UUID playerId, long nowMs) {
        if (playerId == null) return "none";
        AutoBanConfig cfg = this.config;
        boolean knownBanned = knownBannedIds.contains(playerId);
        boolean pendingWave = false;
        for (BanDecision bd : pendingWaveBans) {
            if (playerId.equals(bd.playerId())) {
                pendingWave = true;
                break;
            }
        }
        PlayerEvidence pe = players.get(playerId);
        if (pe == null) {
            return String.format(
                Locale.ROOT,
                "pts=0/%d esp=0 ore=0 phys=0 ml=0 bar=0 xray=0 stare=0 swap=0 latched=%s wave=%s banned=%s",
                cfg.consensusScoreRequired, pendingWave, pendingWave, knownBanned
            );
        }
        synchronized (pe) {
            boolean inGrace = nowMs < pe.graceUntilMs;
            return String.format(
                Locale.ROOT,
                "pts=%d/%d esp=%s ore=%s phys=%d ml=%d(s=%d) bar=%d(s=%d) xray=%d(s=%d) stare=%d(s=%d) swap=%d(s=%d) scaf=%d(s=%d) inv=%d(s=%d) hist=%d grace=%s latched=%s wave=%s banned=%s",
                pe.consensusScore(), cfg.consensusScoreRequired,
                formatHalfUnits(pe.espAttackHalfUnits), formatHalfUnits(pe.oreHitHalfUnits), pe.physicsPoints,
                pe.mlPoints, pe.mlSustainedCount,
                pe.baritonePoints, pe.baritoneSustainedCount,
                pe.xrayPoints, pe.xraySustainedCount,
                pe.espStarePoints, pe.espStareSustainedCount,
                pe.attrSwapPoints, pe.attrSwapSustainedCount,
                pe.scaffoldPoints, pe.scaffoldSustainedCount,
                pe.inventoryMacroPoints, pe.inventoryMacroSustainedCount,
                pe.history.size(), inGrace, pe.bannedLatched, pendingWave, knownBanned
            );
        }
    }

    private static String formatHalfUnits(int halfUnits) {
        if ((halfUnits & 1) == 0) {
            return Integer.toString(halfUnits / 2);
        }
        return String.format(Locale.ROOT, "%.1f", halfUnits * 0.5);
    }
}
