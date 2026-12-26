package com.mlac.fabric.mixin;

import com.mlac.core.AntiEspState;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerVisibilityMixin {
    @Inject(method = "broadcastToPlayer", at = @At("HEAD"), cancellable = true)
    private void mlac$antiEspFilter(ServerPlayer viewer, CallbackInfoReturnable<Boolean> cir) {
        AntiEspState esp = MlAntiCheatFabric.getAntiEsp();
        if (esp == null || !esp.enabled) return;
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (esp.isHidden(viewer.getUUID(), self.getUUID())) {
            cir.setReturnValue(false);
        }
    }
}
