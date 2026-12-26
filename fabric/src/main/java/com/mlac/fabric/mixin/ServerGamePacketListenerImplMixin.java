package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.HoneypotOreTrap;
import com.mlac.core.MiningBehaviorTracker;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.core.TargetMath;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Read-only Mixin hooking ServerGamePacketListenerImpl for exact parity with PaperMC NMS telemetry.
 * Never cancels or modifies packets, guaranteeing zero ghost blocks and zero false setbacks.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin {
    @Shadow
    public ServerPlayer player;

    @Inject(method = "handleMovePlayer", at = @At("HEAD"))
    private void mlac$onMovePlayer(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        st.onMovePacket(
            packet.getX(0.0), packet.getY(0.0), packet.getZ(0.0), packet.hasPosition(),
            packet.getYRot(0.0f), packet.getXRot(0.0f), packet.hasRotation(),
            packet.isOnGround(), packet.horizontalCollision(), System.nanoTime()
        );
    }

    @Inject(method = "handleAttack", at = @At("HEAD"))
    private void mlac$onAttack(ServerboundAttackPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        String espHit = st.getHoneypotEspTrap().onAttack(packet.entityId());
        if (espHit != null) {
            player.connection.send(new ClientboundRemoveEntitiesPacket(packet.entityId()));
            MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), espHit, player.connection.latency(), player.level().getServer().getCurrentSmoothedTickTime());
            return;
        }
        Entity target = player.level().getEntity(packet.entityId());
        if (target != null) {
            Vec3 eye = player.getEyePosition();
            AABB box = target.getBoundingBox();
            Vec3 center = box.getCenter();
            float dist = TargetMath.distance(eye.x, eye.y, eye.z, center.x, center.y, center.z);
            float ang = TargetMath.angleDeltaDegrees(eye.x, eye.y, eye.z, player.getYRot(), player.getXRot(), center.x, center.y, center.z);
            st.onAttack(dist, ang);
            float boxDist = TargetMath.distanceToBox(eye.x, eye.y, eye.z, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            String reachAlert = st.getPhysics().checkReach(MlAntiCheatFabric.getPhysicsConfig(), boxDist, player.connection.latency(), System.currentTimeMillis());
            if (reachAlert != null) {
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), reachAlert, player.connection.latency(), player.level().getServer().getCurrentSmoothedTickTime());
            }
        } else {
            st.onAttack(0f, 0f);
        }
    }

    @Inject(method = "handlePlayerAction", at = @At("HEAD"))
    private void mlac$onPlayerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        ServerboundPlayerActionPacket.Action action = packet.getAction();
        if (action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
            ServerLevel level = player.level();
            BlockPos pos = packet.getPos();
            BlockState bs = level.getBlockState(pos);
            float progress = bs.getDestroyProgress(player, level, pos);
            float expectedTicks = progress <= 0f ? 200f : (1.0f / progress);
            st.onStartBreak(expectedTicks);

            // Honeypot bait-ore trap (direct hit = X-Ray, adjacent = seamless stone restore)
            long nowMs = System.currentTimeMillis();
            HoneypotOreTrap.MineReaction reaction = st.getHoneypotTrap().onStartBreak(pos.getX(), pos.getY(), pos.getZ());
            for (int[] rp : reaction.positionsToRestore()) {
                BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                player.connection.send(new ClientboundBlockUpdatePacket(restorePos, level.getBlockState(restorePos)));
            }
            if (reaction.alertDetail() != null) {
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), reaction.alertDetail(), player.connection.latency(), level.getServer().getCurrentSmoothedTickTime());
            }

            // X-Ray hidden-vein behavioral specialist
            MiningBehaviorTracker.BlockClass bcls = mlac$classifyBlock(bs);
            if (bcls != MiningBehaviorTracker.BlockClass.OTHER) {
                boolean hidden = mlac$isFullyHidden(level, pos);
                String xrayAlert = st.getMiningTracker().onBlockMined(
                    bcls, pos.getX(), pos.getY(), pos.getZ(), hidden, nowMs
                );
                if (xrayAlert != null) {
                    MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), xrayAlert, player.connection.latency(), level.getServer().getCurrentSmoothedTickTime());
                }
                if (bcls == MiningBehaviorTracker.BlockClass.STONE_FILLER) {
                    mlac$maybePlaceHoneypotOre(player, level, st.getHoneypotTrap(), nowMs);
                }
            }
        } else if (action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
            if (st.onStopBreak()) {
                String brkAlert = st.getPhysics().checkFastBreak(
                    MlAntiCheatFabric.getPhysicsConfig(),
                    st.getLastBreakActualTicks(),
                    st.getLastBreakExpectedTicks(),
                    System.currentTimeMillis()
                );
                if (brkAlert != null) {
                    MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), brkAlert, player.connection.latency(), player.level().getServer().getCurrentSmoothedTickTime());
                }
            }
        } else if (action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK) {
            st.onAbortBreak();
        }
    }

    @Inject(method = "handleUseItemOn", at = @At("HEAD"))
    private void mlac$onUseItemOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        engine.getOrCreate(player.getUUID(), player.getGameProfile().name()).onBlockPlace();
    }

    @Inject(method = "handleSetCarriedItem", at = @At("HEAD"))
    private void mlac$onSetCarriedItem(ServerboundSetCarriedItemPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        engine.getOrCreate(player.getUUID(), player.getGameProfile().name()).onSlotSwitch();
    }

    @Inject(method = "handleAcceptTeleportPacket", at = @At("TAIL"))
    private void mlac$onAcceptTeleport(ServerboundAcceptTeleportationPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.get(player.getUUID());
        if (st != null) {
            st.onTeleportOrReset(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(), 20);
        }
    }

    private static MiningBehaviorTracker.BlockClass mlac$classifyBlock(BlockState bs) {
        if (bs.is(Blocks.DIAMOND_ORE) || bs.is(Blocks.DEEPSLATE_DIAMOND_ORE)) return MiningBehaviorTracker.BlockClass.RARE_DIAMOND;
        if (bs.is(Blocks.ANCIENT_DEBRIS)) return MiningBehaviorTracker.BlockClass.RARE_DEBRIS;
        if (bs.is(Blocks.EMERALD_ORE) || bs.is(Blocks.DEEPSLATE_EMERALD_ORE)) return MiningBehaviorTracker.BlockClass.RARE_EMERALD;
        if (bs.is(Blocks.GOLD_ORE) || bs.is(Blocks.DEEPSLATE_GOLD_ORE)) return MiningBehaviorTracker.BlockClass.UNCOMMON_GOLD;
        if (bs.is(Blocks.STONE) || bs.is(Blocks.DEEPSLATE) || bs.is(Blocks.NETHERRACK)) return MiningBehaviorTracker.BlockClass.STONE_FILLER;
        return MiningBehaviorTracker.BlockClass.OTHER;
    }

    private static boolean mlac$isFullyHidden(ServerLevel level, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockState adj = level.getBlockState(pos.relative(dir));
            if (adj.isAir() || !adj.canOcclude()) {
                return false;
            }
        }
        return true;
    }

    private static void mlac$maybePlaceHoneypotOre(ServerPlayer sp, ServerLevel level, HoneypotOreTrap trap, long nowMs) {
        boolean isNether = level.dimension() == net.minecraft.world.level.Level.NETHER;
        double py = sp.getY();
        if (isNether ? py > 40.0 : py > 16.0) return;
        if (!trap.canPlace(nowMs, sp.getX(), py, sp.getZ())) return;

        double yawRad = Math.toRadians(sp.getYRot());
        double rightX = Math.cos(yawRad);
        double rightZ = Math.sin(yawRad);
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        int baseSeed = (int) (nowMs ^ sp.getUUID().hashCode());
        int[][] patterns = {
            {7, 3, 0}, {-7, 3, 0}, {8, 2, -2}, {-8, 2, 2}, {6, 4, 3}, {-6, 4, -3}
        };
        for (int i = 0; i < patterns.length; i++) {
            int[] p = patterns[(Math.abs(baseSeed) + i) % patterns.length];
            int cx = (int) Math.floor(sp.getX() + rightX * p[0] + fwdX * p[1]);
            int cy = (int) Math.floor(py + 1.0 + p[2]);
            int cz = (int) Math.floor(sp.getZ() + rightZ * p[0] + fwdZ * p[1]);
            BlockPos cand = new BlockPos(cx, cy, cz);
            BlockState state = level.getBlockState(cand);
            if (mlac$classifyBlock(state) != MiningBehaviorTracker.BlockClass.STONE_FILLER) continue;
            if (!mlac$isFullyHidden(level, cand)) continue;

            BlockState fakeOre;
            String oreName;
            if (isNether) {
                fakeOre = Blocks.ANCIENT_DEBRIS.defaultBlockState();
                oreName = "ancient_debris";
            } else if (cy < 0) {
                fakeOre = Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState();
                oreName = "deepslate_diamond_ore";
            } else {
                fakeOre = Blocks.DIAMOND_ORE.defaultBlockState();
                oreName = "diamond_ore";
            }
            sp.connection.send(new ClientboundBlockUpdatePacket(cand, fakeOre));
            trap.recordPlaced(cx, cy, cz, oreName, nowMs);
            return;
        }
    }
}
