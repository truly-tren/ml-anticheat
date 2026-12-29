package com.mlac.core;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Pure-Java fallback inference engine matching PyTorch BehaviorConvGRU exactly:
 *   z-score norm -> clamp[-10,10]
 *   -> Conv1d(38->C, k=5, pad=2) + GELU
 *   -> Conv1d(C->C, k=3, pad=1) + GELU
 *   -> GRU(C, H, batch_first=True)
 *   -> MeanPool + MaxPool -> Linear(2H->D) + GELU -> Linear(D->1) + Sigmoid
 */
public final class PureJavaInferenceEngine implements InferenceEngine {
    private final int windowSize;
    private final int inputDim;
    private final int convChannels;
    private final int gruHidden;
    private final int fcHidden;

    private final float[] mean;
    private final float[] invStd;
    private final ThreadLocal<Scratch> scratch;

    // Conv1: [C, inputDim, 5]
    private final float[] c1w, c1b;
    private final int c1k;
    // Conv2: [C, C, 3]
    private final float[] c2w, c2b;
    private final int c2k;
    // GRU (PyTorch order: reset r, update z, new n -> 3*H rows)
    private final float[] gruWih, gruWhh, gruBih, gruBhh;
    // FC1: [fcHidden, 2*H]
    private final float[] fc1w, fc1b;
    // FC2: [1, fcHidden]
    private final float[] fc2w, fc2b;

    public PureJavaInferenceEngine(String jsonWeights) {
        JsonObject root = new Gson().fromJson(jsonWeights, JsonObject.class);
        this.windowSize = root.get("window_size").getAsInt();
        this.inputDim = root.get("input_dim").getAsInt();
        this.convChannels = root.get("conv_channels").getAsInt();
        this.gruHidden = root.get("gru_hidden").getAsInt();
        this.fcHidden = root.get("fc_hidden").getAsInt();
        this.c1k = root.get("conv1_kernel").getAsInt();
        this.c2k = root.get("conv2_kernel").getAsInt();

        this.mean = toFloatArray(root.getAsJsonArray("mean"));
        float[] std = toFloatArray(root.getAsJsonArray("std"));
        this.invStd = new float[std.length];
        for (int i = 0; i < std.length; i++) {
            this.invStd[i] = 1.0f / Math.max(1e-5f, std[i]);
        }
        this.scratch = ThreadLocal.withInitial(() -> new Scratch(windowSize, inputDim, convChannels, gruHidden, fcHidden));
        this.c1w = toFloatArray(root.getAsJsonArray("conv1_w"));
        this.c1b = toFloatArray(root.getAsJsonArray("conv1_b"));
        this.c2w = toFloatArray(root.getAsJsonArray("conv2_w"));
        this.c2b = toFloatArray(root.getAsJsonArray("conv2_b"));
        this.gruWih = toFloatArray(root.getAsJsonArray("gru_w_ih"));
        this.gruWhh = toFloatArray(root.getAsJsonArray("gru_w_hh"));
        this.gruBih = toFloatArray(root.getAsJsonArray("gru_b_ih"));
        this.gruBhh = toFloatArray(root.getAsJsonArray("gru_b_hh"));
        this.fc1w = toFloatArray(root.getAsJsonArray("fc1_w"));
        this.fc1b = toFloatArray(root.getAsJsonArray("fc1_b"));
        this.fc2w = toFloatArray(root.getAsJsonArray("fc2_w"));
        this.fc2b = toFloatArray(root.getAsJsonArray("fc2_b"));
    }

    private static final class Scratch {
        final float[] x0, x1, x2;
        final float[] h, hNew, rGate, zGate, nPre;
        final float[] meanPool, maxPool, pooled, fc1;

        Scratch(int T, int F, int C, int H, int D) {
            this.x0 = new float[F * T];
            this.x1 = new float[C * T];
            this.x2 = new float[C * T];
            this.h = new float[H];
            this.hNew = new float[H];
            this.rGate = new float[H];
            this.zGate = new float[H];
            this.nPre = new float[H];
            this.meanPool = new float[H];
            this.maxPool = new float[H];
            this.pooled = new float[2 * H];
            this.fc1 = new float[D];
        }
    }

    @Override
    public float predict(float[] window) {
        int T = windowSize;
        int F = inputDim;
        int C = convChannels;
        int H = gruHidden;
        int D = fcHidden;

        Scratch sc = scratch.get();

        // Normalized [F, T]
        float[] x0 = sc.x0;
        for (int t = 0; t < T; t++) {
            int row = t * F;
            for (int f = 0; f < F; f++) {
                float v = (window[row + f] - mean[f]) * invStd[f];
                x0[f * T + t] = FeatureSchema.clamp(v, -10f, 10f);
            }
        }

        // Conv1 + GELU -> [C, T]
        conv1dGelu(x0, sc.x1, F, C, T, c1w, c1b, c1k);
        // Conv2 + GELU -> [C, T]
        conv1dGelu(sc.x1, sc.x2, C, C, T, c2w, c2b, c2k);
        float[] x2 = sc.x2;

        // GRU over t=0..T-1 + Mean/Max pooling
        float[] h = sc.h;
        float[] hNew = sc.hNew;
        float[] rGate = sc.rGate;
        float[] zGate = sc.zGate;
        float[] nPre = sc.nPre;
        float[] meanPool = sc.meanPool;
        float[] maxPool = sc.maxPool;
        java.util.Arrays.fill(h, 0f);
        java.util.Arrays.fill(meanPool, 0f);
        java.util.Arrays.fill(maxPool, Float.NEGATIVE_INFINITY);

        for (int t = 0; t < T; t++) {
            for (int g = 0; g < 3; g++) {
                for (int i = 0; i < H; i++) {
                    int gateRow = g * H + i;
                    float sumI = gruBih[gateRow];
                    int wihOff = gateRow * C;
                    for (int c = 0; c < C; c++) {
                        sumI += gruWih[wihOff + c] * x2[c * T + t];
                    }
                    float sumH = gruBhh[gateRow];
                    int whhOff = gateRow * H;
                    for (int j = 0; j < H; j++) {
                        sumH += gruWhh[whhOff + j] * h[j];
                    }
                    if (g == 0) {
                        rGate[i] = sigmoid(sumI + sumH);
                    } else if (g == 1) {
                        zGate[i] = sigmoid(sumI + sumH);
                    } else {
                        nPre[i] = (float) Math.tanh(sumI + rGate[i] * sumH);
                    }
                }
            }
            for (int i = 0; i < H; i++) {
                float hi = (1f - zGate[i]) * nPre[i] + zGate[i] * h[i];
                hNew[i] = hi;
                meanPool[i] += hi;
                if (hi > maxPool[i]) maxPool[i] = hi;
            }
            System.arraycopy(hNew, 0, h, 0, H);
        }

        float invT = 1f / T;
        float[] pooled = sc.pooled;
        for (int i = 0; i < H; i++) {
            pooled[i] = meanPool[i] * invT;
            pooled[H + i] = maxPool[i];
        }

        // FC1 + GELU
        float[] fc1 = sc.fc1;
        int inDim = 2 * H;
        for (int o = 0; o < D; o++) {
            float s = fc1b[o];
            int off = o * inDim;
            for (int i = 0; i < inDim; i++) {
                s += fc1w[off + i] * pooled[i];
            }
            fc1[o] = gelu(s);
        }

        // FC2 + Sigmoid
        float logit = fc2b[0];
        for (int i = 0; i < D; i++) {
            logit += fc2w[i] * fc1[i];
        }
        return FeatureSchema.clamp(sigmoid(logit), 0f, 1f);
    }

    private static void conv1dGelu(float[] in, float[] out, int inCh, int outCh, int T, float[] w, float[] b, int k) {
        int pad = k / 2;
        for (int oc = 0; oc < outCh; oc++) {
            float bias = b[oc];
            int ocW = oc * inCh * k;
            int outRow = oc * T;
            for (int t = 0; t < T; t++) {
                float s = bias;
                for (int ic = 0; ic < inCh; ic++) {
                    int wOff = ocW + ic * k;
                    int inRow = ic * T;
                    for (int ki = 0; ki < k; ki++) {
                        int ti = t + ki - pad;
                        if (ti >= 0 && ti < T) {
                            s += w[wOff + ki] * in[inRow + ti];
                        }
                    }
                }
                out[outRow + t] = gelu(s);
            }
        }
    }

    private static float gelu(float x) {
        // Exact PyTorch GELU approximation using erf-equivalent tanh formula (matches within <1e-4)
        double c = 0.7978845608028654; // sqrt(2/pi)
        double inner = c * (x + 0.044715 * x * x * x);
        return (float) (0.5 * x * (1.0 + Math.tanh(inner)));
    }

    private static float sigmoid(float x) {
        if (x >= 0f) {
            float e = (float) Math.exp(-x);
            return 1f / (1f + e);
        } else {
            float e = (float) Math.exp(x);
            return e / (1f + e);
        }
    }

    private static float[] toFloatArray(JsonArray arr) {
        float[] out = new float[arr.size()];
        for (int i = 0; i < arr.size(); i++) {
            out[i] = arr.get(i).getAsFloat();
        }
        return out;
    }

    @Override
    public String backendName() {
        return "pure-java-fallback";
    }

    @Override
    public void close() {
        scratch.remove();
    }
}
