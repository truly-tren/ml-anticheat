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

        try (OnnxInferenceEngine onnx = new OnnxInferenceEngine(onnxBytes);
             InferenceEngine javaEngine = new PureJavaInferenceEngine(weightsJson)) {
            assertTrue(onnx.supportsDynamicBatching(), "Embedded model.onnx must support dynamic batching");
            assertEquals("onnxruntime-batched", onnx.backendName());
            assertEquals("pure-java-fallback", javaEngine.backendName());
            assertTrue(onnx.preferredBatchSize() >= 32);

            Random rng = new Random(1234);
            float[][] windows = new float[32][];
            float[] singleOnnx = new float[32];
            float maxDiff = 0f;
            for (int i = 0; i < 32; i++) {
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
                windows[i] = w;
                float pOnnx = onnx.predict(w);
                singleOnnx[i] = pOnnx;
                if (i < 16) {
                    float pJava = javaEngine.predict(w);
                    float diff = Math.abs(pOnnx - pJava);
                    if (diff > maxDiff) maxDiff = diff;
                }
            }
            System.out.println("ONNX vs PureJava max abs diff: " + maxDiff);
            assertTrue(maxDiff < 1e-3f, "Parity mismatch between ONNX and pure-Java: " + maxDiff);

            // Verify dynamic batch parity across multiple batch sizes
            float maxBatchDiff = 0f;
            for (int bs : new int[]{1, 2, 7, 16, 32}) {
                float[][] sub = new float[bs][];
                System.arraycopy(windows, 0, sub, 0, bs);
                float[] batchOut = onnx.predictBatch(sub);
                assertEquals(bs, batchOut.length);
                for (int i = 0; i < bs; i++) {
                    maxBatchDiff = Math.max(maxBatchDiff, Math.abs(batchOut[i] - singleOnnx[i]));
                }
            }
            System.out.println("ONNX batch vs single max abs diff: " + maxBatchDiff);
            assertTrue(maxBatchDiff < 1e-5f, "Batch vs single ONNX mismatch: " + maxBatchDiff);
        }
    }
}
