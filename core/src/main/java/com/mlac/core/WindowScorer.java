package com.mlac.core;

import java.util.Arrays;

/**
 * Per-player multi-window probability aggregator and asymmetric suspicion buffer.
 * Zero-allocation during steady state.
 */
public final class WindowScorer {
    private final ScoringConfig config;
    private final float[] recentProbs;
    private final float[] sortBuf;
    private int head = 0;
    private int count = 0;
    private float buffer = 0f;
    private float lastWindowProb = 0f;
    private float lastAggScore = 0f;
    private long lastAlertMs = 0L;
    private boolean punishLatched = false;

    public WindowScorer(ScoringConfig config) {
        this.config = config;
        int cap = Math.max(1, config.recentWindowCount);
        this.recentProbs = new float[cap];
        this.sortBuf = new float[cap];
    }

    public synchronized ScoreResult update(float windowProb, float pingMs, float serverMspt, long nowMs) {
        lastWindowProb = FeatureSchema.clamp(windowProb, 0f, 1f);

        // Server lag grace: decay buffer and never accumulate false violations
        if (serverMspt > config.maxMsptGrace) {
            buffer = Math.max(0f, buffer - config.bufferDecayStep);
            return new ScoreResult(lastWindowProb, lastAggScore, buffer, false, false);
        }

        // Mild scaling for extreme ping (>= 350ms) on borderline spikes
        float effectiveProb = lastWindowProb;
        if (pingMs > config.highPingMs) {
            effectiveProb *= config.highPingScoreScale;
        }

        recentProbs[head] = effectiveProb;
        head = (head + 1) % recentProbs.length;
        if (count < recentProbs.length) count++;

        float agg = aggregate();
        lastAggScore = agg;

        if (agg > config.cheatGrowThreshold) {
            buffer = Math.min(config.maxBuffer, buffer + (agg - config.cheatGrowThreshold) * config.bufferGrowScale);
        } else if (agg < config.legitDecayThreshold) {
            buffer = Math.max(0f, buffer - config.bufferDecayStep);
        }

        boolean shouldAlert = count >= Math.min(2, recentProbs.length)
            && effectiveProb >= config.alertWindowProb
            && agg >= config.alertAggScore
            && buffer >= config.alertBufferThreshold
            && (nowMs - lastAlertMs) >= config.alertCooldownMs;

        if (shouldAlert) {
            lastAlertMs = nowMs;
        }

        if (buffer < config.alertBufferThreshold) {
            punishLatched = false;
        }

        boolean shouldPunish = !punishLatched
            && config.isPunishEnabled()
            && count >= Math.min(3, recentProbs.length)
            && pingMs <= config.highPingMs
            && effectiveProb >= config.alertWindowProb
            && agg >= config.alertAggScore
            && buffer >= config.punishBufferThreshold;

        if (shouldPunish) {
            punishLatched = true;
        }

        return new ScoreResult(lastWindowProb, agg, buffer, shouldAlert, shouldPunish);
    }

    private float aggregate() {
        float sum = 0f;
        int suspiciousCount = 0;
        for (int i = 0; i < count; i++) {
            float v = recentProbs[i];
            sum += v;
            sortBuf[i] = v;
            if (v >= config.suspiciousProb) {
                suspiciousCount++;
            }
        }
        float mean = sum / count;
        Arrays.sort(sortBuf, 0, count);
        float median = (count & 1) == 1
            ? sortBuf[count / 2]
            : 0.5f * (sortBuf[count / 2 - 1] + sortBuf[count / 2]);

        int topCount = Math.max(1, (int) Math.ceil(count * config.topFraction));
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

        float base = config.meanWeight * mean + config.medianWeight * median;
        float score = suspiciousRatio >= config.ratioGate
            ? base + config.topBoost * (topScore - base)
            : base;
        score -= config.spreadPenalty * spread;
        return FeatureSchema.clamp(score, 0f, 1f);
    }

    public synchronized void reset() {
        head = 0;
        count = 0;
        buffer = 0f;
        lastWindowProb = 0f;
        lastAggScore = 0f;
        punishLatched = false;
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
