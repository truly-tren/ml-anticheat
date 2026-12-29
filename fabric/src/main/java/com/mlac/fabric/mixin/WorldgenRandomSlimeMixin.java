package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Opt-in Anti-SeedCracker: decouples slime-chunk derivation from the world seed.
 */
@Mixin(WorldgenRandom.class)
public abstract class WorldgenRandomSlimeMixin {
    @ModifyVariable(
        method = "seedSlimeChunk(IIJJ)Lnet/minecraft/util/RandomSource;",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 0
    )
    private static long mlac$randomizeSlimeSeed(long seed) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.slime()) {
            return rt.deriveSlime(seed);
        }
        return seed;
    }
}
