package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.fabric.MlAntiCheatFabric;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Authoritative world-level explosion hook (TNT, beds, respawn anchors, creepers, crystals, etc.).
 * Runs after ServerExplosion modifies blocks so EVERY player in that dimension — even >64 blocks
 * away where ClientboundExplodePacket is not sent — gets affected bait veins cleared and restored
 * to the exact post-blast server block state.
 */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Vec3 center;
    @Shadow @Final private float radius;

    @Inject(method = "explode", at = @At("TAIL"))
    private void mlac$afterExplode(CallbackInfoReturnable<Integer> cir) {
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null || level == null || center == null) return;
        for (ServerPlayer sp : level.players()) {
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (st == null) continue;
            List<int[]> restore = st.getHoneypotTrap().onExplosion(center.x, center.y, center.z, radius);
            for (int[] rp : restore) {
                BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                sp.connection.send(new ClientboundBlockUpdatePacket(restorePos, level.getBlockState(restorePos)));
            }
        }
    }
}
