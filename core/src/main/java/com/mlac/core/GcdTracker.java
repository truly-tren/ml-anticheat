package com.mlac.core;

/**
 * Running mouse sensitivity GCD mode tracker adapted from SRS-0/AnGuard AimProcessor.
 * Uses bounded circular sample buffers with zero heap allocations after construction.
 */
public final class GcdTracker {
    private static final int MAX_SAMPLES = 80;
    private static final int MIN_SIGNIFICANT = 15;
    private static final float MIN_DIVISOR = 0.005f;
    private static final float QUANT_TOLERANCE = 0.01f;

    private final float[] yawDivisors = new float[MAX_SAMPLES];
    private final float[] pitchDivisors = new float[MAX_SAMPLES];
    private int yawHead = 0, yawCount = 0;
    private int pitchHead = 0, pitchCount = 0;

    private float lastYawDeltaAbs = 0f;
    private float lastPitchDeltaAbs = 0f;
    private float modeYaw = 0f;
    private float modePitch = 0f;

    public float updateYaw(float deltaYaw) {
        float abs = Math.abs(deltaYaw);
        if (abs > 0.001f && abs < 5.0f && lastYawDeltaAbs > 0.001f) {
            float g = approxGcd(abs, lastYawDeltaAbs);
            if (g > MIN_DIVISOR && g < 1.5f) {
                yawDivisors[yawHead] = g;
                yawHead = (yawHead + 1) % MAX_SAMPLES;
                if (yawCount < MAX_SAMPLES) yawCount++;
                if (yawCount >= MIN_SIGNIFICANT) {
                    modeYaw = computeMode(yawDivisors, yawCount);
                }
            }
        }
        if (abs > 0.001f) {
            lastYawDeltaAbs = abs;
        }
        return gcdError(abs, modeYaw);
    }

    public float updatePitch(float deltaPitch) {
        float abs = Math.abs(deltaPitch);
        if (abs > 0.001f && abs < 5.0f && lastPitchDeltaAbs > 0.001f) {
            float g = approxGcd(abs, lastPitchDeltaAbs);
            if (g > MIN_DIVISOR && g < 1.5f) {
                pitchDivisors[pitchHead] = g;
                pitchHead = (pitchHead + 1) % MAX_SAMPLES;
                if (pitchCount < MAX_SAMPLES) pitchCount++;
                if (pitchCount >= MIN_SIGNIFICANT) {
                    modePitch = computeMode(pitchDivisors, pitchCount);
                }
            }
        }
        if (abs > 0.001f) {
            lastPitchDeltaAbs = abs;
        }
        return gcdError(abs, modePitch);
    }

    public void reset() {
        yawHead = yawCount = 0;
        pitchHead = pitchCount = 0;
        lastYawDeltaAbs = lastPitchDeltaAbs = 0f;
        modeYaw = modePitch = 0f;
    }

    private static float gcdError(float absDelta, float mode) {
        if (absDelta <= 0.001f || mode <= MIN_DIVISOR) {
            return 0f;
        }
        float mod = absDelta % mode;
        float dist = Math.min(mod, mode - mod);
        return FeatureSchema.clamp(dist / mode, 0f, 1f);
    }

    private static float approxGcd(float a, float b) {
        if (a < b) {
            float t = a; a = b; b = t;
        }
        for (int i = 0; i < 16 && b > 1e-4f; i++) {
            float r = a - (float) Math.floor(a / b) * b;
            a = b;
            b = r;
        }
        return a;
    }

    private static float computeMode(float[] values, int count) {
        float bestVal = 0f;
        int bestFreq = 0;
        for (int i = 0; i < count; i++) {
            float v = values[i];
            // Relative tolerance prevents ultra-low sensitivities (e.g. 0.02 deg) from
            // merging unrelated GCD remainders into one bucket (0.01 is 50% of 0.02).
            float tol = Math.min(QUANT_TOLERANCE, Math.max(0.0005f, v * 0.15f));
            int freq = 0;
            for (int j = 0; j < count; j++) {
                if (Math.abs(values[j] - v) <= tol) {
                    freq++;
                }
            }
            if (freq > bestFreq) {
                bestFreq = freq;
                bestVal = v;
            }
        }
        return bestFreq >= MIN_SIGNIFICANT / 2 ? bestVal : 0f;
    }
}
