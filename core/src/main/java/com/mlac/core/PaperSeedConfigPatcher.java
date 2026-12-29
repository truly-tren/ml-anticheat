package com.mlac.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Surgical, comment-preserving updater for PaperMC's {@code config/paper-world-defaults.yml}.
 *
 * <p>When {@link AntiSeedCrackerConfig#enabled} is {@code true}, ensures Paper's native
 * {@code feature-seeds.generate-random-seeds-for-all}, {@code structure-seeds.generate-random-seeds-for-all},
 * and {@code entities.spawning.slime-chunk-seed} are configured without disturbing unrelated keys or comments.
 * Creates a one-time {@code .mlac-backup} copy before the first modification.</p>
 */
public final class PaperSeedConfigPatcher {
    public static final String BACKUP_SUFFIX = ".mlac-backup";

    private PaperSeedConfigPatcher() {}

    public record PatchResult(
        boolean modified,
        boolean backupCreated,
        List<String> changes,
        Path targetFile,
        Path backupFile
    ) {}

    /**
     * Patches the Paper world-defaults YAML file on disk if needed.
     * No-op if {@code cfg} is null or disabled, or if all requested keys are already configured.
     */
    public static PatchResult patchFile(Path targetFile, AntiSeedCrackerConfig cfg) throws IOException {
        return patchFile(targetFile, cfg, List.of());
    }

    /**
     * Patches the Paper world-defaults YAML file on disk if needed.
     * When {@code featureIds} is non-empty and {@link AntiSeedCrackerConfig#randomizeFeatureSeeds} is true,
     * also populates any missing {@code feature-seeds.features.<id>} entries directly (working around a
     * Paper 26.4.1 bug where {@code StructureSeedsGeneration} overwrites {@code FeatureSeedsGeneration}
     * on {@code NodePath.path()} when both {@code generate-random-seeds-for-all} flags are enabled).
     * No-op if {@code cfg} is null or disabled, or if all requested keys are already configured.
     */
    public static PatchResult patchFile(Path targetFile, AntiSeedCrackerConfig cfg, Collection<String> featureIds) throws IOException {
        Path backupFile = targetFile.resolveSibling(targetFile.getFileName().toString() + BACKUP_SUFFIX);
        if (cfg == null || !cfg.enabled) {
            return new PatchResult(false, false, List.of(), targetFile, backupFile);
        }

        boolean existed = Files.isRegularFile(targetFile);
        String original = existed ? Files.readString(targetFile, StandardCharsets.UTF_8) : "";
        long candidateSlimeSeed = cfg.secretSeed != 0L ? cfg.secretSeed : AntiSeedCrackerConfig.generateNonZeroSecret();

        PatchTextResult patched = patchContent(original, cfg, candidateSlimeSeed, featureIds);
        if (!patched.modified()) {
            return new PatchResult(false, false, List.of(), targetFile, backupFile);
        }

        boolean backupCreated = false;
        if (existed && !Files.exists(backupFile)) {
            Files.copy(targetFile, backupFile);
            backupCreated = true;
        }
        if (targetFile.getParent() != null) {
            Files.createDirectories(targetFile.getParent());
        }
        Files.writeString(targetFile, patched.content(), StandardCharsets.UTF_8);
        return new PatchResult(true, backupCreated, patched.changes(), targetFile, backupFile);
    }

    public record PatchTextResult(boolean modified, String content, List<String> changes) {}

    /** Pure in-memory YAML patcher for easy unit testing. */
    public static PatchTextResult patchContent(String original, AntiSeedCrackerConfig cfg, long slimeChunkSeed) {
        return patchContent(original, cfg, slimeChunkSeed, List.of());
    }

    /** Pure in-memory YAML patcher with optional direct {@code feature-seeds.features} population. */
    public static PatchTextResult patchContent(
        String original,
        AntiSeedCrackerConfig cfg,
        long slimeChunkSeed,
        Collection<String> featureIds
    ) {
        if (cfg == null || !cfg.enabled) {
            return new PatchTextResult(false, original == null ? "" : original, List.of());
        }

        String text = original == null ? "" : original;
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        boolean trailingNewline = text.isEmpty() || text.endsWith("\n");

        List<String> lines = new ArrayList<>();
        if (!text.isEmpty()) {
            String[] split = text.split("\\r?\\n", -1);
            int limit = split.length;
            if (limit > 0 && split[limit - 1].isEmpty()) {
                limit--;
            }
            for (int i = 0; i < limit; i++) {
                lines.add(split[i]);
            }
        }

        List<String> changes = new ArrayList<>();

        if (cfg.randomizeFeatureSeeds) {
            if (setNestedBooleanTrue(lines, new String[]{"feature-seeds"}, "generate-random-seeds-for-all")) {
                changes.add("feature-seeds.generate-random-seeds-for-all: true");
            }
            if (featureIds != null && !featureIds.isEmpty()) {
                int added = populateMissingFeatureSeeds(lines, featureIds);
                if (added > 0) {
                    changes.add("feature-seeds.features: +" + added + " random seeds");
                }
            }
        }
        if (cfg.randomizeStructureSeeds) {
            if (setNestedBooleanTrue(lines, new String[]{"structure-seeds"}, "generate-random-seeds-for-all")) {
                changes.add("structure-seeds.generate-random-seeds-for-all: true");
            }
        }
        if (cfg.randomizeSlimeChunkSeed) {
            long seedToUse = (slimeChunkSeed == 0L || slimeChunkSeed == AntiSeedCrackerConfig.VANILLA_SLIME_SALT)
                ? AntiSeedCrackerConfig.generateNonZeroSecret()
                : slimeChunkSeed;
            String written = setSlimeChunkSeedIfDefault(lines, seedToUse);
            if (written != null) {
                changes.add("entities.spawning.slime-chunk-seed: " + written);
            }
        }

        if (changes.isEmpty()) {
            return new PatchTextResult(false, text, List.of());
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            sb.append(lines.get(i));
            if (i < lines.size() - 1 || trailingNewline) {
                sb.append(newline);
            }
        }
        return new PatchTextResult(true, sb.toString(), List.copyOf(changes));
    }

    private static boolean setNestedBooleanTrue(List<String> lines, String[] sections, String key) {
        int[] range = ensureSectionPath(lines, sections);
        int start = range[0];
        int end = range[1];
        int childIndent = range[2];

        int keyIdx = findKeyInRange(lines, start, end, childIndent, key);
        if (keyIdx >= 0) {
            String line = lines.get(keyIdx);
            ParsedValue pv = parseValue(line);
            if ("true".equalsIgnoreCase(pv.value())) {
                return false;
            }
            lines.set(keyIdx, pv.prefix() + "true" + pv.suffix());
            return true;
        }

        int insertAt = findInsertPosition(lines, start, end);
        lines.add(insertAt, " ".repeat(childIndent) + key + ": true");
        return true;
    }

    private static String setSlimeChunkSeedIfDefault(List<String> lines, long seedToUse) {
        int[] range = ensureSectionPath(lines, new String[]{"entities", "spawning"});
        int start = range[0];
        int end = range[1];
        int childIndent = range[2];

        int keyIdx = findKeyInRange(lines, start, end, childIndent, "slime-chunk-seed");
        String seedStr = Long.toString(seedToUse);
        if (keyIdx >= 0) {
            String line = lines.get(keyIdx);
            ParsedValue pv = parseValue(line);
            String unquoted = stripQuotes(pv.value()).toLowerCase(Locale.ROOT);
            if (!unquoted.isEmpty() && !"default".equals(unquoted)) {
                // Already set to a custom value (number or explicit non-default); preserve it.
                return null;
            }
            lines.set(keyIdx, pv.prefix() + seedStr + pv.suffix());
            return seedStr;
        }

        int insertAt = findInsertPosition(lines, start, end);
        lines.add(insertAt, " ".repeat(childIndent) + "slime-chunk-seed: " + seedStr);
        return seedStr;
    }

    private static int populateMissingFeatureSeeds(List<String> lines, Collection<String> featureIds) {
        int[] range = ensureSectionPath(lines, new String[]{"feature-seeds", "features"});
        int start = range[0];
        int end = range[1];
        int childIndent = range[2];

        java.util.Set<String> existing = new java.util.HashSet<>();
        for (int i = start; i < end && i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            int indent = leadingSpaces(line);
            if (indent != childIndent) continue;
            String trimmed = line.substring(indent);
            int colon = findYamlKeyEndColon(trimmed);
            if (colon > 0) {
                existing.add(stripQuotes(trimmed.substring(0, colon).trim()));
            }
        }

        int insertAt = findInsertPosition(lines, start, end);
        String indentStr = " ".repeat(childIndent);
        int added = 0;
        for (String id : featureIds) {
            if (id == null || id.isBlank() || existing.contains(id)) continue;
            long seed;
            do {
                seed = AntiSeedCrackerConfig.generateNonZeroSecret();
            } while (seed == -1L);
            lines.add(insertAt++, indentStr + id + ": " + seed);
            existing.add(id);
            added++;
        }
        return added;
    }

    /** Finds the colon separating a YAML key (including namespaced keys like {@code minecraft:ore_diamond}) from its value. */
    private static int findYamlKeyEndColon(String trimmed) {
        int inQuote = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (inQuote != 0) {
                if (c == inQuote) inQuote = 0;
            } else if (c == '\'' || c == '"') {
                inQuote = c;
            } else if (c == ':' && (i + 1 == trimmed.length() || Character.isWhitespace(trimmed.charAt(i + 1)))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Ensures the given YAML section path exists and returns {@code {bodyStart, bodyEnd, childIndent}}.
     */
    private static int[] ensureSectionPath(List<String> lines, String[] sections) {
        int rangeStart = 0;
        int rangeEnd = lines.size();
        int expectedIndent = 0;

        for (String section : sections) {
            int secIdx = findKeyInRange(lines, rangeStart, rangeEnd, expectedIndent, section);
            if (secIdx >= 0) {
                int bodyStart = secIdx + 1;
                int bodyEnd = findBlockEnd(lines, bodyStart, expectedIndent);
                int detectedChildIndent = detectChildIndent(lines, bodyStart, bodyEnd, expectedIndent);
                // If line was e.g. `feature-seeds: {}` convert empty mapping syntax to a block section.
                ParsedValue pv = parseValue(lines.get(secIdx));
                if ("{}".equals(pv.value())) {
                    lines.set(secIdx, " ".repeat(expectedIndent) + section + ":" + pv.suffix());
                }
                rangeStart = bodyStart;
                rangeEnd = bodyEnd;
                expectedIndent = detectedChildIndent;
            } else {
                int insertAt = findInsertPosition(lines, rangeStart, rangeEnd);
                if (expectedIndent == 0 && insertAt > 0 && !lines.get(insertAt - 1).trim().isEmpty()) {
                    lines.add(insertAt, "");
                    insertAt++;
                }
                lines.add(insertAt, " ".repeat(expectedIndent) + section + ":");
                rangeStart = insertAt + 1;
                rangeEnd = insertAt + 1;
                expectedIndent += 2;
            }
        }
        return new int[]{rangeStart, rangeEnd, expectedIndent};
    }

    private static int findKeyInRange(List<String> lines, int start, int end, int expectedIndent, String key) {
        for (int i = start; i < end && i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            int indent = leadingSpaces(line);
            if (indent != expectedIndent) continue;
            String trimmed = line.substring(indent);
            if (matchesYamlKey(trimmed, key)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean matchesYamlKey(String trimmed, String key) {
        if (!trimmed.startsWith(key)) return false;
        int idx = key.length();
        if (idx >= trimmed.length() || trimmed.charAt(idx) != ':') return false;
        return idx + 1 == trimmed.length() || Character.isWhitespace(trimmed.charAt(idx + 1));
    }

    private static int findBlockEnd(List<String> lines, int bodyStart, int parentIndent) {
        for (int i = bodyStart; i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            if (leadingSpaces(line) <= parentIndent) {
                return i;
            }
        }
        return lines.size();
    }

    private static int detectChildIndent(List<String> lines, int bodyStart, int bodyEnd, int parentIndent) {
        for (int i = bodyStart; i < bodyEnd && i < lines.size(); i++) {
            String line = lines.get(i);
            if (isBlankOrComment(line)) continue;
            int indent = leadingSpaces(line);
            if (indent > parentIndent) {
                return indent;
            }
        }
        return parentIndent + 2;
    }

    private static int findInsertPosition(List<String> lines, int start, int end) {
        int pos = Math.min(end, lines.size());
        while (pos > start && lines.get(pos - 1).trim().isEmpty()) {
            pos--;
        }
        return pos;
    }

    private static boolean isBlankOrComment(String line) {
        String t = line.trim();
        return t.isEmpty() || t.startsWith("#");
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    private record ParsedValue(String prefix, String value, String suffix) {}

    private static ParsedValue parseValue(String line) {
        int colon = line.indexOf(':');
        if (colon < 0) {
            return new ParsedValue(line + ": ", "", "");
        }
        String keyPart = line.substring(0, colon + 1);
        String rest = line.substring(colon + 1);

        int commentIdx = findInlineComment(rest);
        String valuePart = commentIdx >= 0 ? rest.substring(0, commentIdx) : rest;
        String commentPart = commentIdx >= 0 ? rest.substring(commentIdx) : "";

        // Keep trailing whitespace before an inline comment
        int valEnd = valuePart.length();
        while (valEnd > 0 && Character.isWhitespace(valuePart.charAt(valEnd - 1))) {
            valEnd--;
        }
        String trailingWs = valuePart.substring(valEnd);
        String valueTrimmed = valuePart.substring(0, valEnd).trim();

        return new ParsedValue(keyPart + " ", valueTrimmed, trailingWs + commentPart);
    }

    private static int findInlineComment(String rest) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '#' && !inSingle && !inDouble) {
                if (i == 0 || Character.isWhitespace(rest.charAt(i - 1))) {
                    return i;
                }
            }
        }
        return -1;
    }
}
