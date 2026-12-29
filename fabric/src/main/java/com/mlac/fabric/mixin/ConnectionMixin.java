package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.PhysicsState;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.fabric.MlAntiCheatFabric;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures true Netty-thread arrival timestamps for container click packets so
 * Fabric's ChestStealer detection is never fooled by main-thread tick quantization.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @Inject(method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"))
    private void mlac$captureClickTime(ChannelHandlerContext ctx, Packet<?> packet, CallbackInfo ci) {
        if (!(packet instanceof ServerboundContainerClickPacket)) return;
        Connection self = (Connection) (Object) this;
        if (!(self.getPacketListener() instanceof ServerGamePacketListenerImpl game) || game.player == null) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.get(game.player.getUUID());
        if (st != null) {
            st.recordContainerClickNettyMs(PhysicsState.monotonicMs());
        }
    }
}
