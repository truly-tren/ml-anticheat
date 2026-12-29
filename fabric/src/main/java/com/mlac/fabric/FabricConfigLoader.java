package com.mlac.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.slf4j.Logger;

/**
 * Loads, creates, and migrates (adds newly introduced default keys without overwriting user values)
 * JSON config files under config/mlac/ for Fabric.
 */
final class FabricConfigLoader {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private FabricConfigLoader() {}

    static <T> T loadOrCreate(Path dataDir, String fileName, Class<T> type, Supplier<T> defaultSupplier, Logger logger) {
        Path file = dataDir.resolve(fileName);
        try {
            Files.createDirectories(dataDir);
            if (Files.isRegularFile(file)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                T loaded = GSON.fromJson(raw, type);
                if (loaded != null) {
                    try {
                        JsonElement existingEl = JsonParser.parseString(raw);
                        JsonElement defaultEl = GSON.toJsonTree(defaultSupplier.get());
                        if (existingEl.isJsonObject() && defaultEl.isJsonObject()) {
                            JsonObject existingObj = existingEl.getAsJsonObject();
                            JsonObject defaultObj = defaultEl.getAsJsonObject();
                            boolean added = false;
                            for (var entry : defaultObj.entrySet()) {
                                if (!existingObj.has(entry.getKey())) {
                                    existingObj.add(entry.getKey(), entry.getValue());
                                    added = true;
                                }
                            }
                            if (added) {
                                Files.writeString(file, GSON.toJson(existingObj), StandardCharsets.UTF_8);
                            }
                        }
                    } catch (Exception mergeErr) {
                        logger.warn("Could not write back new default keys to {}: {}", fileName, mergeErr.getMessage());
                    }
                    return loaded;
                }
            }
            T def = defaultSupplier.get();
            Files.writeString(file, GSON.toJson(def), StandardCharsets.UTF_8);
            return def;
        } catch (IOException e) {
            logger.warn("Failed to read/write {}, using defaults: {}", fileName, e.getMessage());
            return defaultSupplier.get();
        }
    }

    static void save(Path dataDir, String fileName, Object value, Logger logger) {
        Path file = dataDir.resolve(fileName);
        try {
            Files.createDirectories(dataDir);
            Files.writeString(file, GSON.toJson(value), StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.warn("Failed to save {}: {}", fileName, e.getMessage());
        }
    }
}
