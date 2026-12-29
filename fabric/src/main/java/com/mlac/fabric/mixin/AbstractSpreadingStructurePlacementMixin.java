package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Opt-in Anti-SeedCracker: decouples structure frequency-reduction checks (e.g. outposts/mineshafts)
 * from the real world seed.
 */
@Mixin(AbstractSpreadingStructurePlacement.class)
public abstract class AbstractSpreadingStructurePlacementMixin {
    @Shadow
    @Final
    private int salt;

    @ModifyVariable(
        method = "applyAdditionalChunkRestrictions",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 0
    )
    private long mlac$randomizeFrequencySeed(long levelSeed) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.structures()) {
            return rt.deriveStructureFreqSeedFast(levelSeed, this.salt);
        }
        return levelSeed;
    }
}
