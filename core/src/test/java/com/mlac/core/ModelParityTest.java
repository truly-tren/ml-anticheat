package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ModelParityTest {

    @Test
    void onnxAndPureJavaEnginesMatchAndScoreReasonably() throws Exception {
        byte[] onnxBytes;
        String weightsJson;
        try (InputStream is = getClass().getResourceAsStream("/mlac/model.onnx")) {
            assertNotNull(is, "Embedded /mlac/model.onnx missing");
            onnxBytes = is.readAllBytes();
        }
        try (InputStream is = getClass().getResourceAsStream("/mlac/model_weights.json")) {
            assertNotNull(is, "Embedded /mlac/model_weights.json missing");
            weightsJson = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        try (InferenceEngine onnx = new OnnxInferenceEngine(onnxBytes);
             InferenceEngine javaEngine = new PureJavaInferenceEngine(weightsJson)) {
            assertEquals("onnxruntime", onnx.backendName());
            assertEquals("pure-java-fallback", javaEngine.backendName());

            Random rng = new Random(1234);
            float maxDiff = 0f;
            for (int i = 0; i < 16; i++) {
                float[] w = new float[FeatureSchema.WINDOW_FLOATS];
                for (int t = 0; t < FeatureSchema.WINDOW_SIZE; t++) {
                    int b = t * FeatureSchema.NUM_FEATURES;
                    w[b + FeatureSchema.F_DELTA_X] = (float) (rng.nextGaussian() * 0.15);
                    w[b + FeatureSchema.F_DELTA_Z] = (float) (rng.nextGaussian() * 0.15);
                    w[b + FeatureSchema.F_HORIZ_SPEED] = (float) Math.hypot(w[b], w[b + 2]);
                    w[b + FeatureSchema.F_ON_GROUND] = 1f;
                    w[b + FeatureSchema.F_SPEED_MOD] = 1.0f;
                    w[b + FeatureSchema.F_DELTA_YAW] = (float) (rng.nextGaussian() * 4.0);
                    w[b + FeatureSchema.F_PING_MS] = 80f + rng.nextFloat() * 120f;
                    w[b + FeatureSchema.F_SERVER_MSPT] = 18f;
                    w[b + FeatureSchema.F_PACKET_INTERVAL_MS] = 50f;
                    w[b + FeatureSchema.F_PACKETS_PER_TICK] = 1f;
                }
                float pOnnx = onnx.predict(w);
                float pJava = javaEngine.predict(w);
                float diff = Math.abs(pOnnx - pJava);
                if (diff > maxDiff) maxDiff = diff;
            }
            System.out.println("ONNX vs PureJava max abs diff: " + maxDiff);
            assertTrue(maxDiff < 1e-3f, "Parity mismatch between ONNX and pure-Java: " + maxDiff);
        }
    }
}
