package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.fabric.ChunkBaitInjector;
import com.mlac.fabric.MlAntiCheatFabric;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read-only outbound packet hook granting temporary Fly/Speed/NoFall velocity grace
 * on Wind Charges, End Crystals, TNT, Respawn Anchors, Mace/Knockback, and Fishing Rods.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class ServerCommonPacketListenerImplMixin {
    @Inject(method = "handlePong", at = @At("HEAD"))
    private void mlac$onPong(ServerboundPongPacket packet, CallbackInfo ci) {
        if (!((Object) this instanceof ServerGamePacketListenerImpl game)) return;
        ServerPlayer sp = game.player;
        if (sp == null) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.get(sp.getUUID());
        if (st != null) {
            st.getRttTracker().onPong(packet.getId(), System.nanoTime());
        }
    }

    @ModifyVariable(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", at = @At("HEAD"), argsOnly = true)
    private Packet<?> mlac$injectChunkBait(Packet<?> packet) {
        if (!(packet instanceof ClientboundLevelChunkWithLightPacket chunkPkt)) return packet;
        if (!((Object) this instanceof ServerGamePacketListenerImpl game)) return packet;
        ServerPlayer sp = game.player;
        if (sp == null) return packet;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return packet;
        PlayerTelemetryState st = engine.getOrCreate(sp.getUUID(), sp.getGameProfile().name());
        return ChunkBaitInjector.maybeInject(chunkPkt, sp, st.getHoneypotTrap(), System.currentTimeMillis());
    }

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", at = @At("HEAD"))
    private void mlac$onOutboundPacket(Packet<?> packet, ChannelFutureListener listener, CallbackInfo ci) {
        if (!((Object) this instanceof ServerGamePacketListenerImpl game)) return;
        ServerPlayer sp = game.player;
        if (sp == null) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;

        if (packet instanceof ClientboundAddEntityMotionPacket addMot && addMot.id() == sp.getId()) {
            // MC 26.4.1 ServerExplosion impulse (Wind Burst, Wind Charge, TNT, Crystals, Anchors)
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (st != null) {
                Vec3 imp = addMot.impulse();
                st.getPhysics().recordExpectedVelocity(MlAntiCheatFabric.getPhysicsConfig(), imp.x, imp.y, imp.z, st.getEffectivePingMs(sp.connection.latency()));
                // Short liftoff suppression only; extends if the player actually becomes airborne (prevents grounded PvP bypass)
                st.onVelocityLaunch(36, 12, 140);
            }
        } else if (packet instanceof ClientboundSetEntityMotionPacket mot && mot.id() == sp.getId()) {
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (st != null) {
                Vec3 m = mot.movement();
                if (st.getPhysics().consumeSkipExpectedVelocity(m.x, m.y, m.z, com.mlac.core.PhysicsState.monotonicMs())) {
                    return;
                }
                st.getPhysics().recordExpectedVelocity(MlAntiCheatFabric.getPhysicsConfig(), m.x, m.y, m.z, st.getEffectivePingMs(sp.connection.latency()));
                if (m.y >= 0.72 || m.lengthSqr() >= 1.5) {
                    st.onVelocityLaunch(32, 20, 120);
                } else {
                    // Normal/strong melee knockback: physics grace only (never lock ML or AutoBan grace in PvP)
                    st.getPhysics().grantVelocityGrace(m.lengthSqr() >= 0.42 || m.y >= 0.42 ? 28 : 18);
                }
            }
        } else if (packet instanceof ClientboundExplodePacket exp) {
            Vec3 c = exp.center();
            double r = exp.radius() * 2.0 + 8.0;
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (sp.distanceToSqr(c.x, c.y, c.z) <= r * r && st != null) {
                st.onVelocityLaunch(36, 12, 140);
            }
            // Clear & restore any bait veins inside or bordering the blast crater (TNT, beds, anchors, etc.)
            if (st != null) {
                var restore = st.getHoneypotTrap().onExplosion(c.x, c.y, c.z, exp.radius());
                if (!restore.isEmpty()) {
                    sp.level().getServer().execute(() -> {
                        ServerLevel lvl = sp.level();
                        for (int[] rp : restore) {
                            BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                            sp.connection.send(new ClientboundBlockUpdatePacket(restorePos, lvl.getBlockState(restorePos)));
                        }
                    });
                }
            }
        }
    }
}
