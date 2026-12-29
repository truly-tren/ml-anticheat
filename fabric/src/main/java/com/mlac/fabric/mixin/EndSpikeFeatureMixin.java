package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.feature.EndSpikeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Opt-in Anti-SeedCracker: decouples main End island obsidian spike generation from the world seed.
 */
@Mixin(EndSpikeFeature.class)
public abstract class EndSpikeFeatureMixin {
    @Redirect(
        method = "getSpikesForLevel(Lnet/minecraft/world/level/WorldGenLevel;)Ljava/util/List;",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/WorldGenLevel;getSeed()J"
        )
    )
    private static long mlac$randomizeEndSpikeSeed(WorldGenLevel level) {
        long seed = level.getSeed();
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.endSpikes()) {
            return rt.deriveEndSpikes(seed);
        }
        return seed;
    }
}
