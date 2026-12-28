package com.mlac.core;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import java.nio.FloatBuffer;
import java.util.Collections;

/**
 * Off-main-thread ONNX Runtime inference engine with dynamic batching support.
 * Expects model input shape [batch, WINDOW_SIZE (64), NUM_FEATURES (38)] named "input",
 * and output shape [batch, 1] probabilities in [0, 1].
 * Automatically detects whether the loaded model has a dynamic batch dimension;
 * falls back cleanly to per-window inference for static [1, 64, 38] overrides.
 */
public final class OnnxInferenceEngine implements InferenceEngine {
    public static final int DEFAULT_MAX_BATCH_SIZE = 32;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;
    private final boolean dynamicBatch;
    private final int maxBatchSize;
    private final ThreadLocal<float[]> batchBuffer = new ThreadLocal<>();

    public OnnxInferenceEngine(byte[] modelBytes) throws OrtException {
        this(modelBytes, DEFAULT_MAX_BATCH_SIZE);
    }

    public OnnxInferenceEngine(byte[] modelBytes, int maxBatchSize) throws OrtException {
        this.env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setIntraOpNumThreads(1);
        opts.setInterOpNumThreads(1);
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        this.session = env.createSession(modelBytes, opts);
        this.inputName = session.getInputNames().iterator().next();
        this.dynamicBatch = detectDynamicBatch(session, inputName);
        this.maxBatchSize = this.dynamicBatch ? Math.max(1, maxBatchSize) : 1;
    }

    private static boolean detectDynamicBatch(OrtSession session, String inputName) {
        try {
            NodeInfo info = session.getInputInfo().get(inputName);
            if (info != null && info.getInfo() instanceof TensorInfo ti) {
                long[] shape = ti.getShape();
                return shape.length == 3 && shape[0] <= 0;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean supportsDynamicBatching() {
        return dynamicBatch;
    }

    @Override
    public int preferredBatchSize() {
        return maxBatchSize;
    }

    @Override
    public float predict(float[] window) {
        if (window.length != FeatureSchema.WINDOW_FLOATS) {
            throw new IllegalArgumentException("Expected window length " + FeatureSchema.WINDOW_FLOATS + ", got " + window.length);
        }
        long[] shape = {1L, FeatureSchema.WINDOW_SIZE, FeatureSchema.NUM_FEATURES};
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(window), shape);
             OrtSession.Result result = session.run(Collections.singletonMap(inputName, tensor))) {
            Object value = result.get(0).getValue();
            if (value instanceof float[][] mat && mat.length > 0 && mat[0].length > 0) {
                return FeatureSchema.clamp(mat[0][0], 0f, 1f);
            } else if (value instanceof float[] arr && arr.length > 0) {
                return FeatureSchema.clamp(arr[0], 0f, 1f);
            }
            return 0f;
        } catch (OrtException e) {
            throw new RuntimeException("ONNX inference failed", e);
        }
    }

    @Override
    public float[] predictBatch(float[][] windows) {
        int n = windows.length;
        if (n == 0) {
            return new float[0];
        }
        if (n == 1) {
            return new float[]{predict(windows[0])};
        }
        if (!dynamicBatch) {
            float[] out = new float[n];
            for (int i = 0; i < n; i++) {
                out[i] = predict(windows[i]);
            }
            return out;
        }

        int wf = FeatureSchema.WINDOW_FLOATS;
        int needed = n * wf;
        float[] flat = batchBuffer.get();
        if (flat == null || flat.length < needed) {
            flat = new float[Math.max(needed, maxBatchSize * wf)];
            batchBuffer.set(flat);
        }
        for (int i = 0; i < n; i++) {
            float[] w = windows[i];
            if (w.length != wf) {
                throw new IllegalArgumentException("Expected window length " + wf + ", got " + w.length + " at batch index " + i);
            }
            System.arraycopy(w, 0, flat, i * wf, wf);
        }

        long[] shape = {n, FeatureSchema.WINDOW_SIZE, FeatureSchema.NUM_FEATURES};
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(flat, 0, needed), shape);
             OrtSession.Result result = session.run(Collections.singletonMap(inputName, tensor))) {
            float[] out = new float[n];
            Object value = result.get(0).getValue();
            if (value instanceof float[][] mat) {
                int len = Math.min(n, mat.length);
                for (int i = 0; i < len; i++) {
                    if (mat[i] != null && mat[i].length > 0) {
                        out[i] = FeatureSchema.clamp(mat[i][0], 0f, 1f);
                    }
                }
            } else if (value instanceof float[] arr) {
                int len = Math.min(n, arr.length);
                for (int i = 0; i < len; i++) {
                    out[i] = FeatureSchema.clamp(arr[i], 0f, 1f);
                }
            }
            return out;
        } catch (OrtException e) {
            throw new RuntimeException("ONNX batch inference failed (batchSize=" + n + ")", e);
        }
    }

    @Override
    public String backendName() {
        return dynamicBatch ? "onnxruntime-batched" : "onnxruntime";
    }

    @Override
    public void close() {
        batchBuffer.remove();
        try {
            session.close();
        } catch (Exception ignored) {}
    }
}
