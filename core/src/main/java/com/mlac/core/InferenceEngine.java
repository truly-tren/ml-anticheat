package com.mlac.core;

public interface InferenceEngine extends AutoCloseable {
    /**
     * Predict cheat probability in [0, 1] for a chronological window of length WINDOW_SIZE * NUM_FEATURES.
     */
    float predict(float[] window);

    /**
     * Predict cheat probabilities in [0, 1] for a batch of windows.
     * Implementations supporting native/vectorized dynamic batching should override this.
     */
    default float[] predictBatch(float[][] windows) {
        float[] out = new float[windows.length];
        for (int i = 0; i < windows.length; i++) {
            out[i] = predict(windows[i]);
        }
        return out;
    }

    /**
     * Preferred maximum dynamic batch size supported by this backend (1 = single-item only).
     */
    default int preferredBatchSize() {
        return 1;
    }

    /**
     * Human-readable backend name (e.g., "onnxruntime" or "pure-java-fallback").
     */
    String backendName();

    @Override
    default void close() {}
}
