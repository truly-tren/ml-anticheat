package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Opt-in Anti-SeedCracker: derives independent per-feature/decorator and structure decoration seeds
 * during chunk biome decoration, breaking LCG/feature-seed cracking without impacting chunk generation speed.
 */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorDecorationMixin {
    @Redirect(
        method = "applyBiomeDecoration",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/WorldgenRandom;setDecorationSeed(JII)J"
        )
    )
    private long mlac$randomizeDecorationSeed(WorldgenRandom random, long levelSeed, int minBlockX, int minBlockZ) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.features()) {
            return random.setDecorationSeed(rt.deriveDecorationSeed(levelSeed), minBlockX, minBlockZ);
        }
        return random.setDecorationSeed(levelSeed, minBlockX, minBlockZ);
    }

    @Redirect(
        method = "applyBiomeDecoration",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/WorldgenRandom;setFeatureSeed(JII)V",
            ordinal = 1
        )
    )
    private void mlac$randomizeFeatureSeed(WorldgenRandom random, long decorationSeed, int featureIndex, int step) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.features()) {
            long featureKeyHash = (((long) step) << 32) ^ (featureIndex & 0xffffffffL);
            random.setFeatureSeed(rt.deriveFeatureSeedFast(featureKeyHash, decorationSeed), featureIndex, step);
            return;
        }
        random.setFeatureSeed(decorationSeed, featureIndex, step);
    }
}
