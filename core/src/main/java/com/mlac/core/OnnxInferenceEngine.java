package com.mlac.core;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.nio.FloatBuffer;
import java.util.Collections;

/**
 * Off-main-thread ONNX Runtime inference engine.
 * Expects model input shape [1, WINDOW_SIZE (64), NUM_FEATURES (34)] named "input",
 * and output shape [1, 1] probability in [0, 1].
 */
public final class OnnxInferenceEngine implements InferenceEngine {
    private static final long[] INPUT_SHAPE = {1L, FeatureSchema.WINDOW_SIZE, FeatureSchema.NUM_FEATURES};

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;

    public OnnxInferenceEngine(byte[] modelBytes) throws OrtException {
        this.env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setIntraOpNumThreads(1);
        opts.setInterOpNumThreads(1);
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        this.session = env.createSession(modelBytes, opts);
        this.inputName = session.getInputNames().iterator().next();
    }

    @Override
    public float predict(float[] window) {
        if (window.length != FeatureSchema.WINDOW_FLOATS) {
            throw new IllegalArgumentException("Expected window length " + FeatureSchema.WINDOW_FLOATS + ", got " + window.length);
        }
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(window), INPUT_SHAPE);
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
    public String backendName() {
        return "onnxruntime";
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (Exception ignored) {}
    }
}
