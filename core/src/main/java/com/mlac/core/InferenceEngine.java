package com.mlac.core;

public interface InferenceEngine extends AutoCloseable {
    /**
     * Predict cheat probability in [0, 1] for a chronological window of length WINDOW_SIZE * NUM_FEATURES.
     */
    float predict(float[] window);

    /**
     * Human-readable backend name (e.g., "onnxruntime" or "pure-java-fallback").
     */
    String backendName();

    @Override
    default void close() {}
}
