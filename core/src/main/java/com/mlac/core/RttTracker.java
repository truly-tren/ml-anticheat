package com.mlac.core;

/**
 * Hardened per-player RTT tracker driven by server-sent ClientboundPingPacket /
 * ServerboundPongPacket pairs in a dedicated negative ID namespace.
 *
 * Defeats selective KeepAlive latency spoofing (where a client delays KeepAlive
 * replies to inflate vanilla {@code latency()}) and detects selective Pong
 * withholding while movement/combat packets keep arriving.
 * Zero-allocation in steady state and thread-safe across Netty & server tick threads.
 */
public final class RttTracker {
    // Dedicated negative ID space unlikely to collide with vanilla/plugin ping IDs
    static final int ID_BASE = -0x4D4C0000;
    private static final int ID_SPAN = 0x00100000;
    private static final int MAX_PENDING = 16;
    private static final int RTT_HISTORY = 12;

    private static final long PING_INTERVAL_NS = 1_000_000_000L;       // 1s
    private static final long ACTIVE_CLIENT_WINDOW_NS = 500_000_000L;  // 500ms
    private static final long MAX_VALID_RTT_MS = 10_000L;

    private final int[] pendingIds = new int[MAX_PENDING];
    private final long[] pendingSentNs = new long[MAX_PENDING];
    private int pendingCursor = 0;
    private int nextSeq = 0;
    private long lastPingSentNs = 0L;

    private final float[] recentRttsMs = new float[RTT_HISTORY];
    private int rttHead = 0;
    private int rttCount = 0;
    private float smoothedRttMs = 0f;
    private float minRecentRttMs = 0f;
    private int pongCount = 0;
    private long lastPongNs = 0L;
    private long lastClientPacketNs = 0L;
    private boolean spoofSuspected = false;

    public synchronized boolean shouldSendPing(long nowNs) {
        return lastPingSentNs == 0L || (nowNs - lastPingSentNs) >= PING_INTERVAL_NS;
    }

    /**
     * Reserve a unique ping ID and record its send timestamp.
     * Caller should immediately send {@code ClientboundPingPacket(id)}.
     */
    public synchronized int recordPingSent(long nowNs) {
        int id = ID_BASE + nextSeq;
        nextSeq = (nextSeq + 1) & (ID_SPAN - 1);
        pendingIds[pendingCursor] = id;
        pendingSentNs[pendingCursor] = nowNs;
        pendingCursor = (pendingCursor + 1) % MAX_PENDING;
        lastPingSentNs = nowNs;
        return id;
    }

    /**
     * Records an incoming {@code ServerboundPongPacket}.
     * Returns true only if the ID matched an outstanding ping sent by this tracker.
     */
    public synchronized boolean onPong(int id, long nowNs) {
        lastClientPacketNs = nowNs;
        for (int i = 0; i < MAX_PENDING; i++) {
            long sent = pendingSentNs[i];
            if (sent != 0L && pendingIds[i] == id) {
                pendingSentNs[i] = 0L;
                float sampleMs = (nowNs - sent) / 1_000_000.0f;
                if (sampleMs < 0f || sampleMs > MAX_VALID_RTT_MS || Float.isNaN(sampleMs)) {
                    return true;
                }
                recordSample(sampleMs, nowNs);
                return true;
            }
        }
        return false;
    }

    /**
     * Records that a client gameplay packet arrived (move/attack/action/etc.) so
     * unanswered pings can be distinguished from a genuine connection stall.
     */
    public synchronized void onClientPacket(long nowNs) {
        if (nowNs > lastClientPacketNs) {
            lastClientPacketNs = nowNs;
        }
    }

    private void recordSample(float sampleMs, long nowNs) {
        if (pongCount == 0) {
            smoothedRttMs = sampleMs;
        } else {
            // Asymmetric EWMA: track drops fast, damp sudden upward spikes modestly
            float alpha = sampleMs < smoothedRttMs ? 0.35f : 0.20f;
            smoothedRttMs = smoothedRttMs + alpha * (sampleMs - smoothedRttMs);
        }
        recentRttsMs[rttHead] = sampleMs;
        rttHead = (rttHead + 1) % RTT_HISTORY;
        if (rttCount < RTT_HISTORY) {
            rttCount++;
        }
        float min = recentRttsMs[0];
        for (int i = 1; i < rttCount; i++) {
            if (recentRttsMs[i] < min) min = recentRttsMs[i];
        }
        minRecentRttMs = min;
        pongCount++;
        lastPongNs = nowNs;
        spoofSuspected = false;
    }

    /**
     * Returns the hardened effective ping in milliseconds, cross-checking vanilla
     * KeepAlive latency against server-sent Ping/Pong RTT.
     */
    public synchronized float effectivePingMs(float keepAliveLatencyMs, long nowNs) {
        float ka = sanitizePing(keepAliveLatencyMs);
        if (pongCount == 0) {
            spoofSuspected = false;
            return ka;
        }

        long oldestPendingAgeMs = 0L;
        for (int i = 0; i < MAX_PENDING; i++) {
            long sent = pendingSentNs[i];
            if (sent != 0L) {
                long ageMs = Math.max(0L, (nowNs - sent) / 1_000_000L);
                if (ageMs > oldestPendingAgeMs) {
                    oldestPendingAgeMs = ageMs;
                }
            }
        }

        long overdueThresholdMs = Math.max(2_000L, (long) (smoothedRttMs * 4.0f + 1_000.0f));
        boolean clientActivelyTalking = lastClientPacketNs > 0L
            && (nowNs - lastClientPacketNs) <= ACTIVE_CLIENT_WINDOW_NS;

        if (oldestPendingAgeMs > overdueThresholdMs) {
            if (clientActivelyTalking) {
                // Client keeps sending gameplay packets while withholding our Pong replies
                spoofSuspected = true;
                return smoothedRttMs;
            }
            // Genuine connection freeze/stall: fail closed with the higher latency figure
            spoofSuspected = false;
            return Math.max(ka, Math.min(MAX_VALID_RTT_MS, (float) oldestPendingAgeMs));
        }

        // Defeat selective KeepAlive delay (high KeepAlive RTT while Ping/Pong stays fast)
        if (ka > 180.0f && ka > Math.max(smoothedRttMs * 2.5f, smoothedRttMs + 120.0f)) {
            spoofSuspected = true;
            return smoothedRttMs;
        }

        spoofSuspected = false;
        return smoothedRttMs;
    }

    public synchronized float getSmoothedRttMs() {
        return smoothedRttMs;
    }

    public synchronized float getMinRecentRttMs() {
        return minRecentRttMs;
    }

    public synchronized boolean isSpoofSuspected() {
        return spoofSuspected;
    }

    public synchronized boolean hasSample() {
        return pongCount > 0;
    }

    public synchronized int getPongCount() {
        return pongCount;
    }

    public synchronized void reset() {
        for (int i = 0; i < MAX_PENDING; i++) {
            pendingSentNs[i] = 0L;
        }
        pendingCursor = 0;
        lastPingSentNs = 0L;
        rttHead = 0;
        rttCount = 0;
        smoothedRttMs = 0f;
        minRecentRttMs = 0f;
        pongCount = 0;
        lastPongNs = 0L;
        lastClientPacketNs = 0L;
        spoofSuspected = false;
    }

    private static float sanitizePing(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v) || v < 0f) {
            return 0f;
        }
        return Math.min(v, MAX_VALID_RTT_MS);
    }
}
