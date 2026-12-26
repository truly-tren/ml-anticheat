package com.mlac.fabric.mixin;

import com.mlac.fabric.TrackedEntityAccess;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public abstract class TrackedEntityMixin implements TrackedEntityAccess {
    @Shadow
    public abstract void updatePlayer(ServerPlayer player);

    @Override
    public void mlac$updatePlayer(ServerPlayer viewer) {
        updatePlayer(viewer);
    }
}
