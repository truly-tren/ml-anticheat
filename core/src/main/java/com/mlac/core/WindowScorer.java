package com.mlac.core;

import java.util.Arrays;

/**
 * Per-player multi-window probability aggregator and asymmetric suspicion buffer.
 * Zero-allocation during steady state.
 */
public final class WindowScorer {
    private volatile ScoringConfig config;
    private float[] recentProbs;
    private float[] sortBuf;
    private int head = 0;
    private int count = 0;
    private float buffer = 0f;
    private float lastWindowProb = 0f;
    private float lastAggScore = 0f;
    private long lastAlertMs = 0L;
    private long lastPunishSignalMs = 0L;
    private boolean punishLatched = false;
    private record BurstMark(long timestampMs, int points) {}

    private int highConfStreak = 0;
    private long lastBurstMs = -1_000_000L;
    private long lastBurstSignalMs = -1_000_000L;
    private final java.util.ArrayDeque<BurstMark> recentBursts = new java.util.ArrayDeque<>();
    private boolean burstTriggeredThisUpdate = false;

    public WindowScorer(ScoringConfig config) {
        this.config = config;
        int cap = Math.max(1, config.recentWindowCount);
        this.recentProbs = new float[cap];
        this.sortBuf = new float[cap];
    }

    public synchronized ScoreResult update(float windowProb, float pingMs, float serverMspt, long nowMs) {
        ScoringConfig cfg = this.config;
        lastWindowProb = FeatureSchema.clamp(windowProb, 0f, 1f);

        // Server lag grace: decay buffer and never accumulate false violations
        burstTriggeredThisUpdate = false;
        if (serverMspt > cfg.maxMsptGrace) {
            highConfStreak = 0;
            buffer = Math.max(0f, buffer - cfg.bufferDecayStep);
            return new ScoreResult(lastWindowProb, lastAggScore, buffer, false, false);
        }

        // Mild scaling for extreme ping (>= 350ms) on borderline spikes
        float effectiveProb = lastWindowProb;
        if (pingMs > cfg.highPingMs) {
            effectiveProb *= cfg.highPingScoreScale;
        }

        recentProbs[head] = effectiveProb;
        head = (head + 1) % recentProbs.length;
        if (count < recentProbs.length) count++;

        float agg = aggregate(cfg);
        lastAggScore = agg;

        if (agg > cfg.cheatGrowThreshold) {
            buffer = Math.min(cfg.maxBuffer, buffer + (agg - cfg.cheatGrowThreshold) * cfg.bufferGrowScale);
        } else if (agg < cfg.legitDecayThreshold) {
            buffer = Math.max(0f, buffer - cfg.bufferDecayStep);
        }

        boolean shouldAlert = count >= Math.min(2, recentProbs.length)
            && effectiveProb >= cfg.alertWindowProb
            && agg >= cfg.alertAggScore
            && buffer >= cfg.alertBufferThreshold
            && (nowMs - lastAlertMs) >= cfg.alertCooldownMs;

        if (shouldAlert) {
            lastAlertMs = nowMs;
        }

        if (buffer < cfg.alertBufferThreshold) {
            punishLatched = false;
        }

        boolean shouldPunish = !punishLatched
            && cfg.isPunishEnabled()
            && count >= Math.min(3, recentProbs.length)
            && pingMs <= cfg.highPingMs
            && effectiveProb >= cfg.alertWindowProb
            && agg >= cfg.alertAggScore
            && buffer >= cfg.punishBufferThreshold;

        if (shouldPunish) {
            punishLatched = true;
            lastPunishSignalMs = nowMs;
        }

        // Slow-decay toggle-cheater burst tracker:
        // - 2 consecutive p>=0.94 under <=150ms ping -> 2 pts (2 fights emits)
        // - 2 consecutive p>=0.94 under 150..250ms ping -> 1 pt (closes 160-200ms fake-ping bypass safely)
        // - single extreme p>=0.992 under <=150ms ping -> 1 pt (closes sub-1s toggle bypass; random 0.95 glitch = 0 pts)
        if (cfg.burstTrackerEnabled) {
            pruneBursts(nowMs, cfg.burstWindowMs);
            boolean healthyPing = pingMs <= cfg.burstMaxPingMs;
            boolean midPing = !healthyPing && pingMs <= cfg.burstHardMaxPingMs;
            int earnedPoints = 0;
            if ((healthyPing || midPing) && lastWindowProb >= cfg.burstWindowProb) {
                highConfStreak++;
                if (highConfStreak >= Math.max(2, cfg.burstConsecutiveWindows)) {
                    earnedPoints = healthyPing ? 2 : 1;
                } else if (healthyPing && lastWindowProb >= cfg.burstExtremeSingleProb) {
                    earnedPoints = 1;
                }
            } else {
                highConfStreak = 0;
            }
            if (earnedPoints > 0) {
                boolean upgraded = false;
                if (earnedPoints == 2 && !recentBursts.isEmpty() && recentBursts.peekLast().points() == 1
                    && (nowMs - recentBursts.peekLast().timestampMs()) <= 2_500L) {
                    recentBursts.removeLast();
                    recentBursts.addLast(new BurstMark(nowMs, 2));
                    lastBurstMs = nowMs;
                    highConfStreak = 0;
                    upgraded = true;
                } else if ((nowMs - lastBurstMs) >= Math.max(1_000L, cfg.burstCooldownMs)) {
                    lastBurstMs = nowMs;
                    if (highConfStreak >= Math.max(2, cfg.burstConsecutiveWindows)) {
                        highConfStreak = 0;
                    }
                    recentBursts.addLast(new BurstMark(nowMs, earnedPoints));
                    upgraded = true;
                }
                int ptsReq = Math.max(Math.max(2, cfg.burstCountRequired) * 2, cfg.burstPointsRequired);
                if (upgraded && sumBurstPoints() >= ptsReq
                    && (nowMs - lastBurstSignalMs) >= Math.max(1_000L, cfg.burstCooldownMs)) {
                    lastBurstSignalMs = nowMs;
                    burstTriggeredThisUpdate = true;
                }
            }
        }

        return new ScoreResult(lastWindowProb, agg, buffer, shouldAlert, shouldPunish);
    }

    /**
     * Returns true once if the most recent {@link #update} completed a repeat high-confidence
     * toggle-cheater burst (even when the fast suspicion buffer decayed back to 0 between fights).
     */
    public synchronized boolean consumeBurstSignal() {
        ScoringConfig cfg = this.config;
        if (!burstTriggeredThisUpdate) {
            return false;
        }
        burstTriggeredThisUpdate = false;
        return cfg.burstTrackerEnabled
            && cfg.isPunishEnabled()
            && !cfg.punishmentAction.equalsIgnoreCase("KICK");
    }

    public synchronized int getRecentBurstCount(long nowMs) {
        pruneBursts(nowMs, config.burstWindowMs);
        return recentBursts.size();
    }

    public synchronized int getRecentBurstPoints(long nowMs) {
        pruneBursts(nowMs, config.burstWindowMs);
        return sumBurstPoints();
    }

    private int sumBurstPoints() {
        int sum = 0;
        for (BurstMark m : recentBursts) sum += m.points();
        return sum;
    }

    private void pruneBursts(long nowMs, long windowMs) {
        if (windowMs <= 0L) {
            recentBursts.clear();
            return;
        }
        while (!recentBursts.isEmpty() && (nowMs - recentBursts.peekFirst().timestampMs()) > windowMs) {
            recentBursts.removeFirst();
        }
    }

    /**
     * Allows sustained high-confidence ML detections (already latched past punishBufferThreshold)
     * to periodically re-emit to AutoBanEngine for Tier 3 escalation without altering KICK mode.
     */
    public synchronized boolean shouldReemitForAutoBan(float windowProb, float aggScore, float curBuffer, float pingMs, long nowMs) {
        ScoringConfig cfg = this.config;
        if (!punishLatched || !cfg.isPunishEnabled() || cfg.punishmentAction.equalsIgnoreCase("KICK")) {
            return false;
        }
        if (pingMs > cfg.highPingMs) {
            return false;
        }
        if (windowProb < Math.max(0.95f, cfg.alertWindowProb)
            || aggScore < Math.max(0.92f, cfg.alertAggScore)
            || curBuffer < Math.max(18.0f, cfg.punishBufferThreshold)) {
            return false;
        }
        if ((nowMs - lastPunishSignalMs) < 10_000L) {
            return false;
        }
        lastPunishSignalMs = nowMs;
        return true;
    }

    public synchronized void setConfig(ScoringConfig newConfig) {
        if (newConfig == null) return;
        this.config = newConfig;
        int newCap = Math.max(1, newConfig.recentWindowCount);
        if (newCap != recentProbs.length) {
            float[] resized = new float[newCap];
            int keep = Math.min(count, newCap);
            int start = (head - keep + recentProbs.length) % recentProbs.length;
            for (int i = 0; i < keep; i++) {
                resized[i] = recentProbs[(start + i) % recentProbs.length];
            }
            this.recentProbs = resized;
            this.sortBuf = new float[newCap];
            this.count = keep;
            this.head = keep % newCap;
        }
    }

    public ScoringConfig getConfig() {
        return config;
    }

    private float aggregate(ScoringConfig cfg) {
        float sum = 0f;
        int suspiciousCount = 0;
        for (int i = 0; i < count; i++) {
            float v = recentProbs[i];
            sum += v;
            sortBuf[i] = v;
            if (v >= cfg.suspiciousProb) {
                suspiciousCount++;
            }
        }
        float mean = sum / count;
        Arrays.sort(sortBuf, 0, count);
        float median = (count & 1) == 1
            ? sortBuf[count / 2]
            : 0.5f * (sortBuf[count / 2 - 1] + sortBuf[count / 2]);

        int topCount = Math.max(1, (int) Math.ceil(count * cfg.topFraction));
        float topSum = 0f;
        for (int i = count - topCount; i < count; i++) {
            topSum += sortBuf[i];
        }
        float topScore = topSum / topCount;

        float spreadSum = 0f;
        for (int i = 0; i < count; i++) {
            spreadSum += Math.abs(sortBuf[i] - median);
        }
        float spread = spreadSum / count;
        float suspiciousRatio = (float) suspiciousCount / count;

        float base = cfg.meanWeight * mean + cfg.medianWeight * median;
        float score = suspiciousRatio >= cfg.ratioGate
            ? base + cfg.topBoost * (topScore - base)
            : base;
        score -= cfg.spreadPenalty * spread;
        return FeatureSchema.clamp(score, 0f, 1f);
    }

    public synchronized void reset() {
        head = 0;
        count = 0;
        buffer = 0f;
        lastWindowProb = 0f;
        lastAggScore = 0f;
        lastPunishSignalMs = 0L;
        punishLatched = false;
        highConfStreak = 0;
        lastBurstMs = -1_000_000L;
        lastBurstSignalMs = -1_000_000L;
        recentBursts.clear();
        burstTriggeredThisUpdate = false;
    }

    public synchronized float getBuffer() { return buffer; }
    public synchronized float getLastWindowProb() { return lastWindowProb; }
    public synchronized float getLastAggScore() { return lastAggScore; }

    public record ScoreResult(
        float windowProb,
        float aggScore,
        float buffer,
        boolean shouldAlert,
        boolean shouldPunish
    ) {}
}
