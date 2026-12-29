package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AntiSeedCrackerUnitTest {
    @Test
    void defaultsAreStrictlyOptIn() {
        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        assertFalse(cfg.enabled);
        assertFalse(cfg.isActive());
        assertTrue(cfg.randomizeFeatureSeeds);
        assertTrue(cfg.randomizeStructureSeeds);
        assertTrue(cfg.randomizeSlimeChunkSeed);
        assertTrue(cfg.randomizeEndSpikes);
        assertEquals(0L, cfg.secretSeed);
        assertNull(cfg.toRuntimeSeeds());
    }

    @Test
    void runtimeSeedsMatchesStaticDerivationAndRequiresActiveSecret() {
        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = true;
        assertNull(cfg.toRuntimeSeeds());

        long secret = 9876543210123L;
        cfg.secretSeed = secret;
        AntiSeedCrackerConfig.RuntimeSeeds rt = cfg.toRuntimeSeeds();
        assertNotNull(rt);

        long worldSeed = 123456789012345L;
        assertEquals(
            AntiSeedCrackerConfig.deriveLong(secret, AntiSeedCrackerConfig.DOMAIN_CONCENTRIC_RINGS, worldSeed),
            rt.deriveConcentricRings(worldSeed)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveLong(secret, AntiSeedCrackerConfig.DOMAIN_SLIME_CHUNK, worldSeed),
            rt.deriveSlime(worldSeed)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveLong(secret, AntiSeedCrackerConfig.DOMAIN_END_SPIKES, worldSeed),
            rt.deriveEndSpikes(worldSeed)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveLong(secret, AntiSeedCrackerConfig.DOMAIN_FEATURE_BASE, worldSeed),
            rt.deriveDecorationSeed(worldSeed)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveFeatureSeed(secret, 42L, worldSeed),
            rt.deriveFeatureSeedFast(42L, worldSeed)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveStructureSeed(secret, worldSeed, 10387312),
            rt.deriveStructureSeedFast(worldSeed, 10387312)
        );
        assertEquals(
            AntiSeedCrackerConfig.deriveInt(secret, AntiSeedCrackerConfig.DOMAIN_STRUCTURE_SALT, 10387312),
            rt.deriveStructureSaltFast(10387312)
        );
    }

    @Test
    void startupWarningCounterSilencesAfterTenAndRecoversFromCorruptFile(@TempDir Path dir) throws Exception {
        for (int i = 1; i <= AntiSeedCrackerConfig.MAX_STARTUP_WARNINGS; i++) {
            assertEquals(i, AntiSeedCrackerConfig.consumeStartupWarning(dir));
        }
        Path counterFile = dir.resolve(AntiSeedCrackerConfig.WARNING_COUNT_FILE);
        assertEquals("10", Files.readString(counterFile, StandardCharsets.UTF_8).trim());
        assertEquals(0, AntiSeedCrackerConfig.consumeStartupWarning(dir));
        assertEquals(0, AntiSeedCrackerConfig.consumeStartupWarning(dir));
        assertEquals("10", Files.readString(counterFile, StandardCharsets.UTF_8).trim());

        Files.writeString(counterFile, "not-a-number\n", StandardCharsets.UTF_8);
        assertEquals(1, AntiSeedCrackerConfig.consumeStartupWarning(dir));

        Files.writeString(counterFile, "-5\n", StandardCharsets.UTF_8);
        assertEquals(1, AntiSeedCrackerConfig.consumeStartupWarning(dir));
    }

    @Test
    void secretGenerationAndDerivationAreDeterministicAndIndependent() {
        long s1 = AntiSeedCrackerConfig.generateNonZeroSecret();
        assertTrue(s1 > 0L);
        assertNotEquals(AntiSeedCrackerConfig.VANILLA_SLIME_SALT, s1);

        long worldSeed = 123456789012345L;
        long ringsA = AntiSeedCrackerConfig.deriveLong(s1, AntiSeedCrackerConfig.DOMAIN_CONCENTRIC_RINGS, worldSeed);
        long ringsB = AntiSeedCrackerConfig.deriveLong(s1, AntiSeedCrackerConfig.DOMAIN_CONCENTRIC_RINGS, worldSeed);
        assertEquals(ringsA, ringsB);
        assertNotEquals(worldSeed, ringsA);

        long slime = AntiSeedCrackerConfig.deriveLong(s1, AntiSeedCrackerConfig.DOMAIN_SLIME_CHUNK, worldSeed);
        long spikes = AntiSeedCrackerConfig.deriveLong(s1, AntiSeedCrackerConfig.DOMAIN_END_SPIKES, worldSeed);
        assertNotEquals(ringsA, slime);
        assertNotEquals(slime, spikes);

        long struct1 = AntiSeedCrackerConfig.deriveStructureSeed(s1, worldSeed, 10387312);
        long struct2 = AntiSeedCrackerConfig.deriveStructureSeed(s1, worldSeed, 14357617);
        assertNotEquals(struct1, struct2);
        assertNotEquals(struct1, AntiSeedCrackerConfig.deriveStructureSeed(s1 + 1L, worldSeed, 10387312));

        long feat1 = AntiSeedCrackerConfig.deriveFeatureSeed(s1, 0x0001_0000_0002L, 999L);
        long feat2 = AntiSeedCrackerConfig.deriveFeatureSeed(s1, 0x0001_0000_0003L, 999L);
        assertNotEquals(feat1, feat2);

        int salt = AntiSeedCrackerConfig.deriveInt(s1, AntiSeedCrackerConfig.DOMAIN_STRUCTURE_SALT, 10387312);
        assertTrue(salt >= 0);
    }

    @Test
    void disabledConfigDoesNotTouchFileOrCreateBackup(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("paper-world-defaults.yml");
        String original = "feature-seeds:\n  generate-random-seeds-for-all: false\n";
        Files.writeString(file, original, StandardCharsets.UTF_8);

        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = false;
        PaperSeedConfigPatcher.PatchResult res = PaperSeedConfigPatcher.patchFile(file, cfg);

        assertFalse(res.modified());
        assertFalse(res.backupCreated());
        assertFalse(Files.exists(res.backupFile()));
        assertEquals(original, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void patchesExistingPaperConfigPreservingCommentsAndCreatingBackup(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("paper-world-defaults.yml");
        String original = """
            # Top-level Paper comment
            entities:
              spawning:
                all-chunks-are-slime-chunks: false
                # keep this comment
                slime-chunk-seed: default # inline comment
                count-all-mobs-for-spawning: false
            feature-seeds:
              # generate-random-seeds-for-all: false
              generate-random-seeds-for-all: false # feature comment
            structure-seeds: {}
            """;
        Files.writeString(file, original, StandardCharsets.UTF_8);

        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = true;
        cfg.secretSeed = 424242424242L;

        PaperSeedConfigPatcher.PatchResult res = PaperSeedConfigPatcher.patchFile(file, cfg);
        assertTrue(res.modified());
        assertTrue(res.backupCreated());
        assertTrue(Files.isRegularFile(res.backupFile()));
        assertEquals(original, Files.readString(res.backupFile(), StandardCharsets.UTF_8));
        assertEquals(3, res.changes().size());

        String updated = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(updated.contains("# Top-level Paper comment"));
        assertTrue(updated.contains("# keep this comment"));
        assertTrue(updated.contains("slime-chunk-seed: 424242424242 # inline comment"));
        assertTrue(updated.contains("# generate-random-seeds-for-all: false"));
        assertTrue(updated.contains("  generate-random-seeds-for-all: true # feature comment"));
        assertTrue(updated.contains("structure-seeds:\n  generate-random-seeds-for-all: true"));
        assertTrue(updated.contains("all-chunks-are-slime-chunks: false"));
        assertTrue(updated.contains("count-all-mobs-for-spawning: false"));

        // Second run must be a complete no-op (idempotent)
        PaperSeedConfigPatcher.PatchResult second = PaperSeedConfigPatcher.patchFile(file, cfg);
        assertFalse(second.modified());
        assertFalse(second.backupCreated());
        assertTrue(second.changes().isEmpty());
        assertEquals(updated, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void preservesCustomNumericSlimeSeedAndHandlesMissingSections() {
        String original = """
            entities:
              spawning:
                slime-chunk-seed: 777777
            """;
        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = true;

        PaperSeedConfigPatcher.PatchTextResult res = PaperSeedConfigPatcher.patchContent(original, cfg, 999999L);
        assertTrue(res.modified());
        assertTrue(res.content().contains("slime-chunk-seed: 777777"));
        assertFalse(res.content().contains("999999"));
        assertTrue(res.content().contains("feature-seeds:\n  generate-random-seeds-for-all: true"));
        assertTrue(res.content().contains("structure-seeds:\n  generate-random-seeds-for-all: true"));
        assertEquals(2, res.changes().size());
    }

    @Test
    void createsCleanYamlFromEmptyFileAndRespectsCrlf() {
        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = true;
        cfg.randomizeSlimeChunkSeed = false;

        PaperSeedConfigPatcher.PatchTextResult emptyRes = PaperSeedConfigPatcher.patchContent("", cfg, 12345L);
        assertTrue(emptyRes.modified());
        assertTrue(emptyRes.content().contains("feature-seeds:\n  generate-random-seeds-for-all: true"));
        assertTrue(emptyRes.content().contains("structure-seeds:\n  generate-random-seeds-for-all: true"));
        assertFalse(emptyRes.content().contains("slime-chunk-seed"));

        String crlfInput = "feature-seeds:\r\n  generate-random-seeds-for-all: false\r\n";
        PaperSeedConfigPatcher.PatchTextResult crlfRes = PaperSeedConfigPatcher.patchContent(crlfInput, cfg, 12345L);
        assertTrue(crlfRes.modified());
        assertTrue(crlfRes.content().contains("generate-random-seeds-for-all: true\r\n"));
        assertFalse(crlfRes.content().replace("\r\n", "").contains("\n"));
    }

    @Test
    void populatesMissingNamespacedFeatureSeedsAndPreservesExistingEntries() {
        String original = """
            feature-seeds:
              features:
                minecraft:ore_diamond: -1
              generate-random-seeds-for-all: true
            structure-seeds:
              generate-random-seeds-for-all: true
            entities:
              spawning:
                slime-chunk-seed: 777777
            """;
        AntiSeedCrackerConfig cfg = new AntiSeedCrackerConfig();
        cfg.enabled = true;

        var ids = java.util.List.of("minecraft:ore_diamond", "minecraft:ore_iron", "minecraft:amethyst_geode");
        PaperSeedConfigPatcher.PatchTextResult res = PaperSeedConfigPatcher.patchContent(original, cfg, 123L, ids);
        assertTrue(res.modified());
        assertEquals(java.util.List.of("feature-seeds.features: +2 random seeds"), res.changes());
        assertTrue(res.content().contains("minecraft:ore_diamond: -1"));
        assertTrue(res.content().contains("minecraft:ore_iron: "));
        assertTrue(res.content().contains("minecraft:amethyst_geode: "));

        // Idempotent on second run
        PaperSeedConfigPatcher.PatchTextResult second = PaperSeedConfigPatcher.patchContent(res.content(), cfg, 123L, ids);
        assertFalse(second.modified());
        assertTrue(second.changes().isEmpty());
    }
}
