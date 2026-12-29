package com.mlac.fabric.mixin;

import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Opt-in Anti-SeedCracker: decouples stronghold concentric ring generation seed from the world seed.
 */
@Mixin(ChunkGeneratorStructureState.class)
public abstract class ChunkGeneratorStructureStateMixin {
    @Mutable
    @Shadow
    @Final
    private long concentricRingsSeed;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void mlac$randomizeConcentricRingsSeed(CallbackInfo ci) {
        AntiSeedCrackerConfig.RuntimeSeeds rt = MlAntiCheatFabric.getAntiSeedCrackerRuntime();
        if (rt != null && rt.structures()) {
            this.concentricRingsSeed = rt.deriveConcentricRings(this.concentricRingsSeed);
        }
    }
}
