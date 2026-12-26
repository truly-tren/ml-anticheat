package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.fabric.MlAntiCheatFabric;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read-only outbound packet hook granting temporary Fly/Speed/NoFall velocity grace
 * on Wind Charges, End Crystals, TNT, Respawn Anchors, Mace/Knockback, and Fishing Rods.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerImplMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", at = @At("HEAD"))
    private void mlac$onOutboundPacket(Packet<?> packet, ChannelFutureListener listener, CallbackInfo ci) {
        if (!((Object) this instanceof ServerGamePacketListenerImpl game)) return;
        ServerPlayer sp = game.player;
        if (sp == null) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;

        if (packet instanceof ClientboundSetEntityMotionPacket mot && mot.id() == sp.getId()) {
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (st != null) {
                st.getPhysics().grantVelocityGrace(28);
            }
            if (MlAntiCheatFabric.getAutoBanEngine() != null) {
                MlAntiCheatFabric.getAutoBanEngine().grantPlayerGrace(sp.getUUID(), 2_000L, System.currentTimeMillis());
            }
        } else if (packet instanceof ClientboundExplodePacket exp) {
            Vec3 c = exp.center();
            double r = exp.radius() * 2.0 + 8.0;
            if (sp.distanceToSqr(c.x, c.y, c.z) <= r * r) {
                PlayerTelemetryState st = engine.get(sp.getUUID());
                if (st != null) {
                    st.getPhysics().grantVelocityGrace(30);
                }
                if (MlAntiCheatFabric.getAutoBanEngine() != null) {
                    MlAntiCheatFabric.getAutoBanEngine().grantPlayerGrace(sp.getUUID(), 2_500L, System.currentTimeMillis());
                }
            }
        }
    }
}
