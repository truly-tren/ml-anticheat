package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Opt-in Anti-SeedCracker: derives an independent 64-bit seed and salt for each structure set
 * during RandomSpreadStructurePlacement region calculation. Both worldgen and /locate call this
 * method, keeping structure placement 100% self-consistent.
 */
@Mixin(RandomSpreadStructurePlacement.class)
public abstract class RandomSpreadStructurePlacementMixin {
    @Redirect(
        method = "getPotentialStructureChunk",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/WorldgenRandom;setLargeFeatureWithSalt(JIII)V"
        )
    )
    private void mlac$randomizeStructureSeed(WorldgenRandom random, long levelSeed, int regX, int regZ, int salt) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.structures()) {
            long derivedSeed = rt.deriveStructureSeedFast(levelSeed, salt);
            int derivedSalt = rt.deriveStructureSaltFast(salt);
            random.setLargeFeatureWithSalt(derivedSeed, regX, regZ, derivedSalt);
            return;
        }
        random.setLargeFeatureWithSalt(levelSeed, regX, regZ, salt);
    }
}
