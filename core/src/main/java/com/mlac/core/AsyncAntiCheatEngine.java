package com.mlac.core;

import com.google.gson.Gson;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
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
 * Guarantees ZERO main-thread TPS drop via a bounded worker queue that drops windows under extreme load.
 */
public final class AsyncAntiCheatEngine implements AutoCloseable {
    private static final int MAX_QUEUE_CAPACITY = 256;

    private final InferenceEngine inferenceEngine;
    private volatile ScoringConfig config;
    private final Path dataDir;
    private final Consumer<String> logger;
    private final Consumer<AlertEvent> alertCallback;
    private final Consumer<AlertEvent> punishCallback;

    private final ConcurrentHashMap<UUID, PlayerTelemetryState> players = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor executor;
    private final Object recordLock = new Object();
    private final Gson gson = new Gson();

    private final AtomicLong inferencesRun = new AtomicLong();
    private final AtomicLong droppedWindows = new AtomicLong();
    private final AtomicLong totalInferenceNanos = new AtomicLong();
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
        int cap = Math.max(64, config.queueCapacity);
        this.executor = new ThreadPoolExecutor(
            threads, threads,
            60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(cap),
            r -> {
                Thread t = new Thread(r, "MLAC-Inference");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            },
            (r, exec) -> droppedWindows.incrementAndGet()
        );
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
        players.remove(id);
    }

    public ScoringConfig getConfig() {
        return config;
    }

    public void setConfig(ScoringConfig config) {
        this.config = config;
    }

    /**
     * Submits a copied 64-tick window snapshot for off-thread inference (and optional JSONL recording).
     * Never blocks the main server thread.
     */
    public void submitWindow(PlayerTelemetryState state, float[] window, float pingMs, float serverMspt) {
        String label = state.getRecordLabel();
        String sessionId = state.getRecordSessionId();
        UUID id = state.getPlayerId();
        String name = state.getPlayerName();

        executor.execute(() -> {
            if (label != null && dataDir != null) {
                writeRecordedWindow(label, name, id.toString(), sessionId, pingMs, serverMspt, window);
            }
            long start = System.nanoTime();
            float prob;
            try {
                prob = inferenceEngine.predict(window);
            } catch (Throwable t) {
                logger.accept("Inference error for " + name + ": " + t.getMessage());
                return;
            }
            long elapsed = System.nanoTime() - start;
            inferencesRun.incrementAndGet();
            totalInferenceNanos.addAndGet(elapsed);

            WindowScorer.ScoreResult res = state.getScorer().update(prob, pingMs, serverMspt, System.currentTimeMillis());
            if (res.shouldAlert() || res.shouldPunish()) {
                String category = classifyCategory(window);
                AlertEvent ev = new AlertEvent(
                    id, name,
                    res.windowProb(), res.aggScore(), res.buffer(),
                    pingMs, serverMspt, category, System.currentTimeMillis()
                );
                if (res.shouldAlert()) {
                    totalAlerts.incrementAndGet();
                    alertCallback.accept(ev);
                }
                if (res.shouldPunish()) {
                    punishCallback.accept(ev);
                }
            }
        });
    }

    /**
     * Records a window to JSONL without running ML scoring or firing alerts/punishments.
     * Used during /mlac record while ML evaluation is suppressed by verified launches.
     */
    public void submitRecordOnly(PlayerTelemetryState state, float[] window, float pingMs, float serverMspt) {
        String label = state.getRecordLabel();
        if (label == null || dataDir == null) return;
        String sessionId = state.getRecordSessionId();
        String playerId = state.getPlayerId().toString();
        String name = state.getPlayerName();
        executor.execute(() -> writeRecordedWindow(label, name, playerId, sessionId, pingMs, serverMspt, window));
    }

    private void writeRecordedWindow(String label, String playerName, String playerId, String sessionId, float pingMs, float serverMspt, float[] window) {
        try {
            Path dir = dataDir.resolve("recordings");
            Files.createDirectories(dir);
            Path file = dir.resolve(label + ".jsonl");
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
                try (BufferedWriter bw = Files.newBufferedWriter(
                    file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND
                )) {
                    bw.write(line);
                    bw.newLine();
                }
            }
            recordedWindows.incrementAndGet();
        } catch (IOException e) {
            logger.accept("Failed to write recorded window: " + e.getMessage());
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

    public StatusSnapshot status() {
        long runs = inferencesRun.get();
        double avgMicros = runs > 0 ? (totalInferenceNanos.get() / 1000.0) / runs : 0.0;
        return new StatusSnapshot(
            inferenceEngine.backendName(),
            players.size(),
            runs,
            droppedWindows.get(),
            totalAlerts.get(),
            recordedWindows.get(),
            avgMicros,
            executor.getQueue().size()
        );
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        inferenceEngine.close();
    }

    public record StatusSnapshot(
        String backend,
        int trackedPlayers,
        long inferencesRun,
        long droppedWindows,
        long totalAlerts,
        long recordedWindows,
        double avgInferenceMicros,
        int queueDepth
    ) {}
}
