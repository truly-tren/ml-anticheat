package com.mlac.fabric.mixin;

import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.AutoBanEngine;
import com.mlac.core.HoneypotOreTrap;
import com.mlac.core.MiningBehaviorTracker;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.core.TargetMath;
import com.mlac.fabric.MlAntiCheatFabric;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin hooking ServerGamePacketListenerImpl for exact parity with PaperMC NMS telemetry,
 * cancelling clearly violating attacks (Reach/Hitboxes/Honeypot ESP) and breaks (FastBreak/bait ore).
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

    @Inject(method = "handleAttack", at = @At("HEAD"), cancellable = true)
    private void mlac$onAttack(ServerboundAttackPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        long nowNs = System.nanoTime();
        st.getRttTracker().onClientPacket(nowNs);
        st.getAttributeSwapDetector().onAttack(nowNs, st.getEffectivePingMs(player.connection.latency()), player.level().getServer().getCurrentSmoothedTickTime());
        com.mlac.core.HoneypotEspTrap trap = st.getHoneypotEspTrap();
        if (trap.matchesActive(packet.entityId())) {
            player.connection.send(new ClientboundRemoveEntitiesPacket(packet.entityId()));
            boolean occluded = MlAntiCheatFabric.isBaitOccluded(player, player.level(), trap);
            String espHit = trap.onAttack(packet.entityId(), occluded);
            if (espHit != null) {
                float ping = st.getEffectivePingMs(player.connection.latency());
                float mspt = player.level().getServer().getCurrentSmoothedTickTime();
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), espHit, ping, mspt);
                MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, espHit, ping, mspt);
            }
            if (MlAntiCheatFabric.getPhysicsConfig().cancelViolations) {
                ci.cancel();
            }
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
            float ping = st.getEffectivePingMs(player.connection.latency());
            float mspt = player.level().getServer().getCurrentSmoothedTickTime();
            long atkNowMs = com.mlac.core.PhysicsState.monotonicMs();
            float allowedReach = mlac$allowedBaseReach(player);
            String reachAlert = st.getPhysics().checkReach(MlAntiCheatFabric.getPhysicsConfig(), boxDist, ping, mspt, atkNowMs, allowedReach);
            if (reachAlert != null) {
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), reachAlert, ping, mspt);
                MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, reachAlert, ping, mspt);
            }
            double rayLen = Math.max(boxDist + 2.0, allowedReach + 1.0);
            float missCur = TargetMath.rayDistanceToBox(eye.x, eye.y, eye.z, player.getYRot(), player.getXRot(), rayLen, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            float missPrev = TargetMath.rayDistanceToBox(eye.x, eye.y, eye.z, st.getLastYaw(), st.getLastPitch(), rayLen, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            float rayMiss = Math.min(missCur, missPrev);
            String hbAlert = st.getPhysics().checkHitbox(MlAntiCheatFabric.getPhysicsConfig(), rayMiss, dist, mlac$extraHitboxMargin(player), st.getLastAngVel(), ping, mspt, atkNowMs);
            if (hbAlert != null) {
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), hbAlert, ping, mspt);
                MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, hbAlert, ping, mspt);
            }
            if (MlAntiCheatFabric.getPhysicsConfig().cancelViolations
                && (st.getPhysics().wasLastReachViolated() || st.getPhysics().wasLastHitboxViolated())) {
                ci.cancel();
            }
        } else {
            st.onAttack(0f, 0f);
        }
    }

    @Inject(method = "handlePlayerAction", at = @At("HEAD"), cancellable = true)
    private void mlac$onPlayerAction(ServerboundPlayerActionPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        st.getRttTracker().onClientPacket(System.nanoTime());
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
            if (progress >= 1.0f) {
                // Instamine blocks only send START_DESTROY_BLOCK (never STOP_DESTROY_BLOCK)
                MlAntiCheatFabric.restoreNeighborBaitsForOthers(player, pos);
            }
            HoneypotOreTrap.MineReaction reaction = st.getHoneypotTrap().onStartBreak(pos.getX(), pos.getY(), pos.getZ());
            for (int[] rp : reaction.positionsToRestore()) {
                BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                player.connection.send(new ClientboundBlockUpdatePacket(restorePos, level.getBlockState(restorePos)));
            }
            if (reaction.alertDetail() != null) {
                float ping = st.getEffectivePingMs(player.connection.latency());
                float mspt = level.getServer().getCurrentSmoothedTickTime();
                MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), reaction.alertDetail(), ping, mspt);
                MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, reaction.alertDetail(), ping, mspt);
                if (MlAntiCheatFabric.getPhysicsConfig().cancelViolations) {
                    ci.cancel();
                    return;
                }
            }

            // Track player's actual mined ore preference so bait veins adapt naturally
            String oreFamily = MlAntiCheatFabric.oreFamilyForBlock(bs);
            if (oreFamily != null) {
                st.getHoneypotTrap().recordMinedOre(oreFamily, nowMs);
            }

            // X-Ray hidden-vein behavioral specialist
            MiningBehaviorTracker.BlockClass bcls = mlac$classifyBlock(bs);
            if (bcls != MiningBehaviorTracker.BlockClass.OTHER) {
                boolean hidden = mlac$isFullyHidden(level, pos);
                String xrayAlert = st.getMiningTracker().onBlockMined(
                    bcls, pos.getX(), pos.getY(), pos.getZ(), hidden, nowMs
                );
                if (xrayAlert != null) {
                    float ping = st.getEffectivePingMs(player.connection.latency());
                    float mspt = level.getServer().getCurrentSmoothedTickTime();
                    MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), xrayAlert, ping, mspt);
                    MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.XRAY_HEURISTIC, xrayAlert, ping, mspt);
                }
            }
        } else if (action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
            if (st.onStopBreak()) {
                float ping = st.getEffectivePingMs(player.connection.latency());
                float mspt = player.level().getServer().getCurrentSmoothedTickTime();
                String brkAlert = st.getPhysics().checkFastBreak(
                    MlAntiCheatFabric.getPhysicsConfig(),
                    st.getLastBreakActualTicks(),
                    st.getLastBreakExpectedTicks(),
                    ping,
                    mspt,
                    com.mlac.core.PhysicsState.monotonicMs()
                );
                if (brkAlert != null) {
                    MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), brkAlert, ping, mspt);
                    MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, brkAlert, ping, mspt);
                }
                if (MlAntiCheatFabric.getPhysicsConfig().cancelViolations && st.getPhysics().wasLastFastBreakViolated()) {
                    BlockPos pos = packet.getPos();
                    player.connection.send(new ClientboundBlockUpdatePacket(pos, player.level().getBlockState(pos)));
                    ci.cancel();
                    return;
                }
            }
            MlAntiCheatFabric.restoreNeighborBaitsForOthers(player, packet.getPos());
        } else if (action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK) {
            st.onAbortBreak();
            st.getPhysics().clearPendingCancelBreak();
        } else if (action == ServerboundPlayerActionPacket.Action.STAB) {
            long stabNowMs = com.mlac.core.PhysicsState.monotonicMs();
            st.onAttack(0f, 0f);
            if (mlac$hasLungeSpear(player) || st.recentlyHeldLungeSpear(stabNowMs, 400L)) {
                st.markLungeSpearHeld(stabNowMs);
                st.onVelocityLaunch(36, 16, 120);
            }
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private boolean mlac$preUseWasSolid = false;

    @Inject(method = "handleUseItemOn", at = @At("HEAD"))
    private void mlac$onUseItemOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        mlac$preUseWasSolid = true;
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        st.onBlockPlace();
        net.minecraft.world.phys.BlockHitResult hr = packet.hitResult();
        BlockPos placed = hr.getBlockPos().relative(hr.getDirection());
        ItemStack held = player.getItemInHand(packet.hand());
        if (held.getItem() instanceof BlockItem bi && bi.getBlock().defaultBlockState().isSolid()) {
            mlac$preUseWasSolid = player.level().getBlockState(placed).isSolid();
        }
    }

    @Inject(method = "handleUseItemOn", at = @At("TAIL"))
    private void mlac$afterUseItemOn(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
        if (mlac$preUseWasSolid || player == null || !player.level().getServer().isSameThread()) return;
        mlac$preUseWasSolid = true;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        net.minecraft.world.phys.BlockHitResult hr = packet.hitResult();
        BlockPos placed = hr.getBlockPos().relative(hr.getDirection());
        if (!player.level().getBlockState(placed).isSolid()) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        float ping = st.getEffectivePingMs(player.connection.latency());
        float mspt = player.level().getServer().getCurrentSmoothedTickTime();
        String scafAlert = st.getScaffoldDetector().onBlockPlace(
            placed.getX(), placed.getY(), placed.getZ(),
            player.getX(), player.getY(), player.getZ(),
            player.getXRot(), player.isShiftKeyDown(),
            player.isInWater() || player.isInLava(),
            player.isFallFlying() || player.isAutoSpinAttack(),
            player.isPassenger(),
            ping, mspt, com.mlac.core.PhysicsState.monotonicMs()
        );
        if (scafAlert != null) {
            MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), scafAlert, ping, mspt);
            MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.SCAFFOLD, scafAlert, ping, mspt);
        }
    }

    @Inject(method = "handleContainerClick", at = @At("HEAD"))
    private void mlac$onContainerClick(ServerboundContainerClickPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        boolean quickOrSwap = packet.containerInput() == ContainerInput.QUICK_MOVE
            || packet.containerInput() == ContainerInput.SWAP;
        double hs = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        BlockState below = player.getBlockStateOn();
        boolean onIce = below.is(Blocks.ICE) || below.is(Blocks.PACKED_ICE) || below.is(Blocks.BLUE_ICE) || below.is(Blocks.FROSTED_ICE);
        boolean movingFast = !player.isInWater() && !player.isInLava() && !player.isFallFlying() && !player.isPassenger()
            && player.hurtTime == 0 && player.onGround() && !onIce && (player.isSprinting() || hs >= 0.14);
        int slot = packet.slotNum();
        int btn = packet.buttonNum();
        boolean isTotemItem = player.containerMenu.getCarried().is(Items.TOTEM_OF_UNDYING)
            || (slot >= 0 && slot < player.containerMenu.slots.size() && player.containerMenu.getSlot(slot).getItem().is(Items.TOTEM_OF_UNDYING))
            || (btn >= 0 && btn < 9 && player.getInventory().getItem(btn).is(Items.TOTEM_OF_UNDYING));
        long clickMs = st.consumeContainerClickNettyMs(com.mlac.core.PhysicsState.monotonicMs());
        float ping = st.getEffectivePingMs(player.connection.latency());
        float mspt = player.level().getServer().getCurrentSmoothedTickTime();
        String invAlert = st.getInventoryMacroDetector().onContainerClick(
            packet.containerId(), slot, btn,
            quickOrSwap, movingFast, isTotemItem, ping, mspt, clickMs
        );
        if (invAlert != null) {
            MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), invAlert, ping, mspt);
            MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.INVENTORY_MACRO, invAlert, ping, mspt);
        }
    }

    @Inject(method = "handleUseItem", at = @At("HEAD"))
    private void mlac$onUseItem(ServerboundUseItemPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread() || !player.isFallFlying()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        ItemStack stack = player.getItemInHand(packet.hand());
        Fireworks fw = stack.get(DataComponents.FIREWORKS);
        if (fw != null) {
            PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
            st.onFireworkBoost(Math.max(60, (fw.flightDuration() + 1) * 20 + 25));
        }
    }

    @Inject(method = "handleSetCarriedItem", at = @At("HEAD"))
    private void mlac$onSetCarriedItem(ServerboundSetCarriedItemPacket packet, CallbackInfo ci) {
        if (player == null || !player.level().getServer().isSameThread()) return;
        AsyncAntiCheatEngine engine = MlAntiCheatFabric.getEngine();
        if (engine == null) return;
        PlayerTelemetryState st = engine.getOrCreate(player.getUUID(), player.getGameProfile().name());
        st.onSlotSwitch();
        int slot = packet.getSlot();
        if (slot >= 0 && slot < 9 && mlac$isLungeSpear(player.getInventory().getItem(slot), player.level())) {
            st.markLungeSpearHeld(com.mlac.core.PhysicsState.monotonicMs());
        }
        long swapNowNs = System.nanoTime();
        st.getRttTracker().onClientPacket(swapNowNs);
        float ping = st.getEffectivePingMs(player.connection.latency());
        float mspt = player.level().getServer().getCurrentSmoothedTickTime();
        String swapAlert = st.getAttributeSwapDetector().onSlotChange(slot, swapNowNs, ping, mspt);
        if (swapAlert != null) {
            MlAntiCheatFabric.emitPhysicsAlert(player.getGameProfile().name(), swapAlert, ping, mspt);
            MlAntiCheatFabric.recordBanSignal(player.getUUID(), player.getGameProfile().name(), AutoBanEngine.SignalType.ATTRIBUTE_SWAP, swapAlert, ping, mspt);
        }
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
        if (MlAntiCheatFabric.getAutoBanEngine() != null) {
            MlAntiCheatFabric.getAutoBanEngine().grantPlayerGrace(player.getUUID(), 2_000L, System.currentTimeMillis());
        }
    }

    /**
     * Hotfix for vanilla MC 26.3/26.4 log spam: keep the real support-block resync
     * intact while silencing the noisy "standing on air - force-sending blocks below" INFO line.
     */
    @Redirect(
        method = "forceSendPlayerSupportBlocks",
        at = @At(
            value = "INVOKE",
            target = "Lorg/slf4j/Logger;info(Ljava/lang/String;Ljava/lang/Object;)V"
        ),
        require = 0
    )
    private void mlac$silenceStandingOnAirLog(org.slf4j.Logger logger, String message, Object playerName) {
        // Intentionally silenced; block resync itself still runs normally.
    }

    private static float mlac$allowedBaseReach(ServerPlayer sp) {
        double reach = Math.max(3.0, sp.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE));
        AttackRange ar = sp.getMainHandItem().get(DataComponents.ATTACK_RANGE);
        if (ar != null) {
            reach = Math.max(reach, ar.effectiveMaxRange(sp) + ar.hitboxMargin());
        }
        return (float) reach;
    }

    private static float mlac$extraHitboxMargin(ServerPlayer sp) {
        AttackRange ar = sp.getMainHandItem().get(DataComponents.ATTACK_RANGE);
        return ar != null ? Math.max(0f, ar.hitboxMargin()) : 0f;
    }

    private static boolean mlac$hasLungeSpear(ServerPlayer sp) {
        ServerLevel level = sp.level();
        return mlac$isLungeSpear(sp.getMainHandItem(), level) || mlac$isLungeSpear(sp.getOffhandItem(), level);
    }

    private static boolean mlac$isLungeSpear(ItemStack stack, ServerLevel level) {
        if (stack == null || stack.isEmpty() || !stack.has(DataComponents.PIERCING_WEAPON)) {
            return false;
        }
        var lunge = level.registryAccess()
            .lookupOrThrow(Registries.ENCHANTMENT)
            .get(Enchantments.LUNGE)
            .orElse(null);
        return lunge != null && EnchantmentHelper.getItemEnchantmentLevel(lunge, stack) > 0;
    }

    private static MiningBehaviorTracker.BlockClass mlac$classifyBlock(BlockState bs) {
        if (bs.is(Blocks.DIAMOND_ORE) || bs.is(Blocks.DEEPSLATE_DIAMOND_ORE)) return MiningBehaviorTracker.BlockClass.RARE_DIAMOND;
        if (bs.is(Blocks.ANCIENT_DEBRIS)) return MiningBehaviorTracker.BlockClass.RARE_DEBRIS;
        if (bs.is(Blocks.EMERALD_ORE) || bs.is(Blocks.DEEPSLATE_EMERALD_ORE)) return MiningBehaviorTracker.BlockClass.RARE_EMERALD;
        if (bs.is(Blocks.GOLD_ORE) || bs.is(Blocks.DEEPSLATE_GOLD_ORE)) return MiningBehaviorTracker.BlockClass.UNCOMMON_GOLD;
        if (bs.is(Blocks.STONE) || bs.is(Blocks.DEEPSLATE) || bs.is(Blocks.NETHERRACK)
            || bs.is(Blocks.TUFF) || bs.is(Blocks.GRANITE) || bs.is(Blocks.DIORITE)
            || bs.is(Blocks.ANDESITE) || bs.is(Blocks.BLACKSTONE) || bs.is(Blocks.BASALT)) {
            return MiningBehaviorTracker.BlockClass.STONE_FILLER;
        }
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
}
