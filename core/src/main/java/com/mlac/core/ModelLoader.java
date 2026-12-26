package com.mlac.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Loads the ML model: tries ONNX Runtime first (external override or embedded /mlac/model.onnx),
 * then falls back transparently to PureJavaInferenceEngine (/mlac/model_weights.json).
 */
public final class ModelLoader {
    public static final String EMBEDDED_ONNX = "/mlac/model.onnx";
    public static final String EMBEDDED_WEIGHTS = "/mlac/model_weights.json";

    private ModelLoader() {}

    public static InferenceEngine load(Path dataDir, ClassLoader classLoader, Consumer<String> logger) {
        // 1. Try external model.onnx override if present
        if (dataDir != null) {
            Path extOnnx = dataDir.resolve("model.onnx");
            if (Files.isRegularFile(extOnnx)) {
                try {
                    byte[] bytes = Files.readAllBytes(extOnnx);
                    InferenceEngine engine = new OnnxInferenceEngine(bytes);
                    logger.accept("Loaded external ONNX model from " + extOnnx + " (backend=" + engine.backendName() + ")");
                    return engine;
                } catch (Throwable t) {
                    logger.accept("Failed to load external ONNX model (" + t.getMessage() + "), trying embedded model...");
                }
            }
        }

        // 2. Try embedded ONNX Runtime model
        try {
            byte[] bytes = readResource(classLoader, EMBEDDED_ONNX);
            if (bytes != null && bytes.length > 0) {
                InferenceEngine engine = new OnnxInferenceEngine(bytes);
                logger.accept("Loaded embedded model.onnx (backend=" + engine.backendName() + ", " + bytes.length + " bytes)");
                return engine;
            }
        } catch (Throwable t) {
            logger.accept("ONNX Runtime unavailable (" + t.getClass().getSimpleName() + ": " + t.getMessage() + "), using pure-Java fallback.");
        }

        // 3. External weights JSON override
        if (dataDir != null) {
            Path extWeights = dataDir.resolve("model_weights.json");
            if (Files.isRegularFile(extWeights)) {
                try {
                    String json = Files.readString(extWeights, StandardCharsets.UTF_8);
                    InferenceEngine engine = new PureJavaInferenceEngine(json);
                    logger.accept("Loaded external weights JSON from " + extWeights + " (backend=" + engine.backendName() + ")");
                    return engine;
                } catch (Throwable t) {
                    logger.accept("Failed to load external weights JSON: " + t.getMessage());
                }
            }
        }

        // 4. Embedded pure-Java fallback weights
        try {
            byte[] bytes = readResource(classLoader, EMBEDDED_WEIGHTS);
            if (bytes != null && bytes.length > 0) {
                String json = new String(bytes, StandardCharsets.UTF_8);
                InferenceEngine engine = new PureJavaInferenceEngine(json);
                logger.accept("Loaded embedded model_weights.json (backend=" + engine.backendName() + ")");
                return engine;
            }
        } catch (Throwable t) {
            throw new IllegalStateException("No usable ML model found in resources or dataDir", t);
        }

        throw new IllegalStateException("Neither " + EMBEDDED_ONNX + " nor " + EMBEDDED_WEIGHTS + " found on classpath");
    }

    private static byte[] readResource(ClassLoader cl, String path) throws IOException {
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        try (InputStream is = cl != null ? cl.getResourceAsStream(trimmed) : ModelLoader.class.getResourceAsStream(path)) {
            if (is == null) {
                try (InputStream fallback = ModelLoader.class.getResourceAsStream(path)) {
                    return fallback != null ? fallback.readAllBytes() : null;
                }
            }
            return is.readAllBytes();
        }
    }
}
