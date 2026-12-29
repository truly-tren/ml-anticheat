package com.mlac.core;

import com.google.gson.Gson;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Shared async ML anti-cheat coordinator.
 *
 * Uses per-player latest-window coalescing over a bounded deduplicated FIFO queue:
 * - Each player occupies at most ONE pending queue slot (strictly bounded, fair round-robin).
 * - If a newer immutable snapshot arrives while a player is still queued, it replaces the stale
 *   snapshot in place (keeping FIFO turn and counting a coalesced window, never mutating any
 *   snapshot currently read by a worker thread).
 * - Missing/coalesced/dropped inference is strictly missing evidence (never updates WindowScorer).
 * - /mlac record writes run on a separate bounded executor so coalescing never drops training data.
 */
public final class AsyncAntiCheatEngine implements AutoCloseable {
    private record PendingSnapshot(
        UUID playerId,
        String playerName,
        PlayerTelemetryState state,
        float[] window,
        float pingMs,
        float serverMspt,
        long submittedNs
    ) {}

    private final InferenceEngine inferenceEngine;
    private volatile ScoringConfig config;
    private final Path dataDir;
    private final Consumer<String> logger;
    private final Consumer<AlertEvent> alertCallback;
    private final Consumer<AlertEvent> punishCallback;

    private final ConcurrentHashMap<UUID, PlayerTelemetryState> players = new ConcurrentHashMap<>();

    // Per-player coalescing FIFO queue (guarded strictly by queueLock for O(1) nanosecond swaps)
    private final Object queueLock = new Object();
    private final int queueCapacity;
    private final ArrayDeque<UUID> pendingOrder = new ArrayDeque<>();
    private final HashMap<UUID, PendingSnapshot> pendingByPlayer = new HashMap<>();
    private final Thread[] workers;
    private volatile boolean closing = false;
    private int peakQueueDepth = 0;

    // Separate executor for /mlac record so coalescing never drops training samples
    private final ThreadPoolExecutor recordExecutor;

    private final Object recordLock = new Object();
    private final Map<String, BufferedWriter> activeRecordWriters = new HashMap<>();
    private final Map<String, Integer> pendingFlushCounts = new HashMap<>();
    private boolean recordDirCreated = false;
    private final Gson gson = new Gson();

    private final AtomicLong inferencesRun = new AtomicLong();
    private final AtomicLong batchesRun = new AtomicLong();
    private final AtomicLong batchFallbacks = new AtomicLong();
    private final AtomicLong droppedWindows = new AtomicLong();
    private final AtomicLong coalescedWindows = new AtomicLong();
    private final AtomicLong totalInferenceNanos = new AtomicLong();
    private final AtomicLong maxWaitNanos = new AtomicLong();
    private final AtomicLong totalAlerts = new AtomicLong();
    private final AtomicLong recordedWindows = new AtomicLong();

    public AsyncAntiCheatEngine(
        InferenceEngine inferenceEngine,
        ScoringConfig config,
        Path dataDir,
        Consumer<String> logger,
        Consumer<AlertEvent> alertCallback,
        Consumer<AlertEvent> punishCallback
    ) {
        this.inferenceEngine = inferenceEngine;
        this.config = config;
        this.dataDir = dataDir;
        this.logger = logger;
        this.alertCallback = alertCallback;
        this.punishCallback = punishCallback;

        int threads = Math.max(1, config.inferenceThreads);
        this.queueCapacity = Math.max(1, config.queueCapacity);

        this.recordExecutor = new ThreadPoolExecutor(
            1, 1,
            60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1024),
            r -> {
                Thread t = new Thread(r, "MLAC-Recorder");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 2);
                return t;
            },
            (r, exec) -> { /* Never block server thread on extreme disk stall */ }
        );

        this.workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(this::workerLoop, "MLAC-Inference-" + i);
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            t.start();
            this.workers[i] = t;
        }
    }

    private void workerLoop() {
        final List<PendingSnapshot> batch = new ArrayList<>();
        while (true) {
            batch.clear();
            ScoringConfig cfg = this.config;
            int maxBatch = Math.max(1, Math.min(Math.max(1, cfg.batchMaxSize), inferenceEngine.preferredBatchSize()));
            int waitMs = maxBatch > 1 ? Math.max(0, cfg.batchWaitMs) : 0;

            synchronized (queueLock) {
                while (pendingOrder.isEmpty() && !closing) {
                    try {
                        queueLock.wait();
                    } catch (InterruptedException e) {
                        if (closing) return;
                    }
                }
                if (closing && pendingOrder.isEmpty()) {
                    return;
                }
                drainIntoBatchLocked(batch, maxBatch);

                if (waitMs > 0 && !closing && !batch.isEmpty() && batch.size() < maxBatch) {
                    long deadlineNs = System.nanoTime() + waitMs * 1_000_000L;
                    while (batch.size() < maxBatch && !closing) {
                        drainIntoBatchLocked(batch, maxBatch);
                        if (batch.size() >= maxBatch || closing) break;
                        long remNs = deadlineNs - System.nanoTime();
                        if (remNs <= 0L) break;
                        try {
                            queueLock.wait(remNs / 1_000_000L, (int) (remNs % 1_000_000L));
                        } catch (InterruptedException e) {
                            if (closing) break;
                        }
                    }
                    drainIntoBatchLocked(batch, maxBatch);
                }
            }

            if (batch.isEmpty()) {
                continue;
            }

            // Filter out any player that disconnected while waiting to form the batch
            int count = 0;
            for (int i = 0; i < batch.size(); i++) {
                PendingSnapshot snap = batch.get(i);
                if (!snap.state().isRemoved()) {
                    batch.set(count++, snap);
                }
            }
            if (count == 0) {
                continue;
            }
            while (batch.size() > count) {
                batch.remove(batch.size() - 1);
            }

            long batchStartNs = System.nanoTime();
            for (int i = 0; i < count; i++) {
                long waitNs = Math.max(0L, batchStartNs - batch.get(i).submittedNs());
                maxWaitNanos.accumulateAndGet(waitNs, Math::max);
            }

            float[] probs;
            boolean[] valid = new boolean[count];
            long start = System.nanoTime();
            if (count == 1) {
                probs = new float[1];
                PendingSnapshot snap = batch.get(0);
                try {
                    probs[0] = inferenceEngine.predict(snap.window());
                    valid[0] = true;
                } catch (Throwable t) {
                    logger.accept("Inference error for " + snap.playerName() + ": " + t.getMessage());
                }
            } else {
                float[][] windows = new float[count][];
                for (int i = 0; i < count; i++) {
                    windows[i] = batch.get(i).window();
                }
                try {
                    probs = inferenceEngine.predictBatch(windows);
                    for (int i = 0; i < count; i++) {
                        valid[i] = i < probs.length;
                    }
                } catch (Throwable batchErr) {
                    batchFallbacks.incrementAndGet();
                    logger.accept("Batch inference error (size=" + count + "), falling back to per-window: " + batchErr.getMessage());
                    probs = new float[count];
                    for (int i = 0; i < count; i++) {
                        PendingSnapshot snap = batch.get(i);
                        try {
                            probs[i] = inferenceEngine.predict(snap.window());
                            valid[i] = true;
                        } catch (Throwable t) {
                            logger.accept("Inference error for " + snap.playerName() + ": " + t.getMessage());
                        }
                    }
                }
            }
            long elapsed = System.nanoTime() - start;

            int succeeded = 0;
            for (int i = 0; i < count; i++) {
                if (valid[i]) succeeded++;
            }
            if (succeeded > 0) {
                inferencesRun.addAndGet(succeeded);
                batchesRun.incrementAndGet();
                totalInferenceNanos.addAndGet(elapsed);
            }

            long nowMs = System.currentTimeMillis();
            for (int i = 0; i < count; i++) {
                if (!valid[i]) continue;
                PendingSnapshot snap = batch.get(i);
                if (snap.state().isRemoved()) {
                    continue;
                }
                WindowScorer.ScoreResult res = snap.state().getScorer().update(
                    probs[i], snap.pingMs(), snap.serverMspt(), nowMs
                );
                boolean burstPunish = snap.state().getScorer().consumeBurstSignal();
                boolean reemitPunish = !res.shouldPunish()
                    && snap.state().getScorer().shouldReemitForAutoBan(res.windowProb(), res.aggScore(), res.buffer(), snap.pingMs(), nowMs);
                boolean emitPunish = res.shouldPunish() || reemitPunish || burstPunish;
                boolean emitAlert = res.shouldAlert() || (burstPunish && !res.shouldAlert());
                if (emitAlert || emitPunish) {
                    String category = classifyCategory(snap.window());
                    if (burstPunish && !res.shouldPunish() && !reemitPunish) {
                        category = "BURST-" + category;
                    }
                    AlertEvent ev = new AlertEvent(
                        snap.playerId(), snap.playerName(),
                        res.windowProb(), res.aggScore(), res.buffer(),
                        snap.pingMs(), snap.serverMspt(), category, nowMs
                    );
                    if (emitAlert) {
                        totalAlerts.incrementAndGet();
                        alertCallback.accept(ev);
                    }
                    if (emitPunish) {
                        punishCallback.accept(ev);
                    }
                }
            }
        }
    }

    private void drainIntoBatchLocked(List<PendingSnapshot> batch, int maxBatch) {
        while (batch.size() < maxBatch && !pendingOrder.isEmpty()) {
            UUID uid = pendingOrder.pollFirst();
            PendingSnapshot snap = pendingByPlayer.remove(uid);
            if (snap != null && !snap.state().isRemoved()) {
                batch.add(snap);
            }
        }
    }

    public PlayerTelemetryState getOrCreate(UUID id, String name) {
        PlayerTelemetryState st = players.computeIfAbsent(id, u -> new PlayerTelemetryState(u, name, config));
        if (name != null) st.setPlayerName(name);
        return st;
    }

    public PlayerTelemetryState get(UUID id) {
        return players.get(id);
    }

    public void remove(UUID id) {
        PlayerTelemetryState st = players.remove(id);
        if (st != null) {
            st.markRemoved();
        }
        synchronized (queueLock) {
            if (pendingByPlayer.remove(id) != null) {
                pendingOrder.remove(id);
            }
        }
    }

    public ScoringConfig getConfig() {
        return config;
    }

    public void setConfig(ScoringConfig config) {
        if (config == null) return;
        ScoringConfig prev = this.config;
        if (prev != null && (prev.inferenceThreads != config.inferenceThreads || prev.queueCapacity != config.queueCapacity)) {
            logger.accept("[MLAC] inference-threads / queue-capacity changes require a server restart to take effect.");
        }
        this.config = config;
        for (PlayerTelemetryState st : players.values()) {
            st.getScorer().setConfig(config);
        }
    }

    /**
     * Submits an immutable 64-tick window snapshot for off-thread inference (and optional JSONL recording).
     * Never blocks the main server thread. Coalesces pending snapshots per player in place while
     * preserving FIFO fairness.
     */
    public void submitWindow(PlayerTelemetryState state, float[] window, float pingMs, float serverMspt) {
        if (state == null || state.isRemoved()) return;

        String label = state.getRecordLabel();
        UUID id = state.getPlayerId();
        String name = state.getPlayerName();
        if (label != null && dataDir != null) {
            String sessionId = state.getRecordSessionId();
            recordExecutor.execute(() -> writeRecordedWindow(label, name, id.toString(), sessionId, pingMs, serverMspt, window));
        }

        PendingSnapshot snap = new PendingSnapshot(id, name, state, window, pingMs, serverMspt, System.nanoTime());
        synchronized (queueLock) {
            if (closing || state.isRemoved()) return;
            // Coalesce in place FIRST so already-queued players refresh even at 100% queue capacity
            PendingSnapshot prev = pendingByPlayer.get(id);
            if (prev != null) {
                pendingByPlayer.put(id, snap);
                coalescedWindows.incrementAndGet();
                return;
            }
            if (pendingByPlayer.size() >= queueCapacity) {
                droppedWindows.incrementAndGet();
                return;
            }
            pendingByPlayer.put(id, snap);
            pendingOrder.addLast(id);
            int sz = pendingByPlayer.size();
            if (sz > peakQueueDepth) {
                peakQueueDepth = sz;
            }
            queueLock.notify();
        }
    }

    /**
     * Records a window to JSONL without running ML scoring or firing alerts/punishments.
     * Used during /mlac record while ML evaluation is suppressed by verified launches.
     */
    public void submitRecordOnly(PlayerTelemetryState state, float[] window, float pingMs, float serverMspt) {
        if (state == null || state.isRemoved()) return;
        String label = state.getRecordLabel();
        if (label == null || dataDir == null) return;
        String sessionId = state.getRecordSessionId();
        String playerId = state.getPlayerId().toString();
        String name = state.getPlayerName();
        recordExecutor.execute(() -> writeRecordedWindow(label, name, playerId, sessionId, pingMs, serverMspt, window));
    }

    private void writeRecordedWindow(String label, String playerName, String playerId, String sessionId, float pingMs, float serverMspt, float[] window) {
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("label", label.equalsIgnoreCase("cheat") ? 1 : 0);
            row.put("player", playerName);
            row.put("playerId", playerId);
            if (sessionId != null) {
                row.put("sessionId", sessionId);
            }
            row.put("ts", System.currentTimeMillis());
            row.put("pingMs", pingMs);
            row.put("serverMspt", serverMspt);
            row.put("window", window);
            String line = gson.toJson(row);
            synchronized (recordLock) {
                if (!recordDirCreated) {
                    Files.createDirectories(dataDir.resolve("recordings"));
                    recordDirCreated = true;
                }
                BufferedWriter bw = activeRecordWriters.get(label);
                if (bw == null) {
                    Path file = dataDir.resolve("recordings").resolve(label + ".jsonl");
                    bw = Files.newBufferedWriter(
                        file, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND
                    );
                    activeRecordWriters.put(label, bw);
                }
                bw.write(line);
                bw.newLine();
                int unflushed = pendingFlushCounts.getOrDefault(label, 0) + 1;
                if (unflushed >= 8) {
                    bw.flush();
                    pendingFlushCounts.put(label, 0);
                } else {
                    pendingFlushCounts.put(label, unflushed);
                }
            }
            recordedWindows.incrementAndGet();
        } catch (IOException e) {
            synchronized (recordLock) {
                BufferedWriter bad = activeRecordWriters.remove(label);
                pendingFlushCounts.remove(label);
                if (bad != null) {
                    try { bad.close(); } catch (IOException ignored) {}
                }
            }
            logger.accept("Failed to write recorded window: " + e.getMessage());
        }
    }

    public void flushRecordWriters() {
        recordExecutor.execute(() -> {
            synchronized (recordLock) {
                for (var entry : activeRecordWriters.entrySet()) {
                    try {
                        entry.getValue().flush();
                        pendingFlushCounts.put(entry.getKey(), 0);
                    } catch (IOException ignored) {}
                }
            }
        });
    }

    private void closeRecordWriters() {
        synchronized (recordLock) {
            for (BufferedWriter bw : activeRecordWriters.values()) {
                try {
                    bw.flush();
                    bw.close();
                } catch (IOException ignored) {}
            }
            activeRecordWriters.clear();
            pendingFlushCounts.clear();
        }
    }

    /**
     * Lightweight readable category hint for staff alert messages (NOT used for classification).
     */
    private static String classifyCategory(float[] window) {
        int nf = FeatureSchema.NUM_FEATURES;
        int ws = FeatureSchema.WINDOW_SIZE;
        int badBreak = 0;
        int fastTimer = 0;
        int highSnap = 0;
        int highSpeed = 0;
        for (int t = 0; t < ws; t++) {
            int b = t * nf;
            if (window[b + FeatureSchema.F_BREAK_COMPLETED] > 0.5f
                && window[b + FeatureSchema.F_BREAK_DURATION_RATIO] < 0.65f) {
                badBreak++;
            }
            if (window[b + FeatureSchema.F_PACKET_INTERVAL_MS] < 44.0f
                && window[b + FeatureSchema.F_PACKET_INTERVAL_MS] > 5.0f) {
                fastTimer++;
            }
            if (window[b + FeatureSchema.F_ANG_VEL] > 45.0f
                && window[b + FeatureSchema.F_GCD_ERR_YAW] > 0.25f) {
                highSnap++;
            }
            if (window[b + FeatureSchema.F_HORIZ_SPEED] > 0.48f
                && window[b + FeatureSchema.F_IS_GLIDING] < 0.5f
                && window[b + FeatureSchema.F_IS_VEHICLE] < 0.5f) {
                highSpeed++;
            }
        }
        int cats = (badBreak >= 2 ? 1 : 0) + (fastTimer >= 16 ? 1 : 0) + (highSnap >= 3 ? 1 : 0) + (highSpeed >= 10 ? 1 : 0);
        if (cats > 1) return "MULTI";
        if (badBreak >= 2) return "MINING";
        if (highSnap >= 3) return "AIM";
        if (fastTimer >= 16) return "TIMER";
        if (highSpeed >= 10) return "MOVEMENT";
        return "BEHAVIOR";
    }

    public long batchesRun() {
        return batchesRun.get();
    }

    public long batchFallbacks() {
        return batchFallbacks.get();
    }

    public double avgBatchSize() {
        long b = batchesRun.get();
        return b > 0 ? (double) inferencesRun.get() / b : 0.0;
    }

    public StatusSnapshot status() {
        long runs = inferencesRun.get();
        double avgMicros = runs > 0 ? (totalInferenceNanos.get() / 1000.0) / runs : 0.0;
        double maxWaitMicros = maxWaitNanos.get() / 1000.0;
        int qDepth;
        int peakQ;
        synchronized (queueLock) {
            qDepth = pendingByPlayer.size();
            peakQ = peakQueueDepth;
        }
        return new StatusSnapshot(
            inferenceEngine.backendName(),
            players.size(),
            runs,
            droppedWindows.get(),
            coalescedWindows.get(),
            totalAlerts.get(),
            recordedWindows.get(),
            avgMicros,
            maxWaitMicros,
            qDepth,
            peakQ
        );
    }

    @Override
    public void close() {
        synchronized (queueLock) {
            closing = true;
            queueLock.notifyAll();
        }
        long deadline = System.currentTimeMillis() + 3_000L;
        for (Thread w : workers) {
            long rem = Math.max(0L, deadline - System.currentTimeMillis());
            try {
                w.join(rem);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (w.isAlive()) {
                w.interrupt();
            }
        }
        recordExecutor.shutdown();
        try {
            if (!recordExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                recordExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            recordExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        closeRecordWriters();
        inferenceEngine.close();
    }

    public record StatusSnapshot(
        String backend,
        int trackedPlayers,
        long inferencesRun,
        long droppedWindows,
        long coalescedWindows,
        long totalAlerts,
        long recordedWindows,
        double avgInferenceMicros,
        double maxWaitMicros,
        int queueDepth,
        int peakQueueDepth
    ) {}
}
