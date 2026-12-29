package com.mlac.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mlac.core.AlertEvent;
import com.mlac.core.AntiEspState;
import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.AutoBanConfig;
import com.mlac.core.AutoBanEngine;
import com.mlac.core.HoneypotEspTrap;
import com.mlac.core.InferenceEngine;
import com.mlac.core.MiningBehaviorTracker;
import com.mlac.core.ModelLoader;
import com.mlac.core.PhysicsConfig;
import com.mlac.core.PhysicsState;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.core.ScoringConfig;
import com.mlac.core.TargetMath;
import com.mojang.brigadier.Command;
import net.minecraft.commands.arguments.StringArgument;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.UseEffects;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric 26.4.1 server-side ML Behavioral Anti-Cheat mod.
 * Shares the exact same 64-tick feature tensors, ScoringConfig, and embedded model.onnx as Paper.
 */
public final class MlAntiCheatFabric implements ModInitializer {
    public static final String MOD_ID = "mlac";
    public static final Logger LOGGER = LoggerFactory.getLogger("MLAntiCheat");

    private static AsyncAntiCheatEngine ENGINE;
    private static ScoringConfig CONFIG;
    private static PhysicsConfig PHYSICS_CONFIG;
    private static AutoBanConfig AUTO_BAN_CONFIG;
    private static AutoBanEngine AUTO_BAN_ENGINE;
    private static AntiEspState ANTI_ESP;
    private static volatile AntiSeedCrackerConfig ANTI_SEED_CRACKER;
    private static volatile AntiSeedCrackerConfig.RuntimeSeeds ANTI_SEED_CRACKER_RUNTIME;
    private static final FabricAntiEspController ANTI_ESP_CONTROLLER = new FabricAntiEspController();
    private static int ANTI_ESP_TICK_COUNTER = 0;
    private static int EVIDENCE_EVICT_COUNTER = 0;
    private static MinecraftServer SERVER;
    private static final Set<UUID> ALERT_SUBSCRIBERS = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> EXEMPT_GAMEMODE_PLAYERS = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.atomic.AtomicLong HEAD_ROT_FAILURES = new java.util.concurrent.atomic.AtomicLong();

    public static AsyncAntiCheatEngine getEngine() {
        return ENGINE;
    }

    public static PhysicsConfig getPhysicsConfig() {
        return PHYSICS_CONFIG;
    }

    public static AntiEspState getAntiEsp() {
        return ANTI_ESP;
    }

    public static AntiSeedCrackerConfig getAntiSeedCrackerConfig() {
        return ANTI_SEED_CRACKER;
    }

    public static AntiSeedCrackerConfig.RuntimeSeeds getAntiSeedCrackerRuntime() {
        return ANTI_SEED_CRACKER_RUNTIME;
    }

    public static AutoBanEngine getAutoBanEngine() {
        return AUTO_BAN_ENGINE;
    }

    @Override
    public void onInitialize() {
        Path dataDir = FabricLoader.getInstance().getConfigDir().resolve("mlac");
        CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "config.json", ScoringConfig.class, ScoringConfig::new, LOGGER);
        PHYSICS_CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "physics.json", PhysicsConfig.class, PhysicsConfig::new, LOGGER);
        AUTO_BAN_CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "autoban.json", AutoBanConfig.class, AutoBanConfig::new, LOGGER);
        ANTI_ESP = FabricConfigLoader.loadOrCreate(dataDir, "antiesp.json", AntiEspState.class, AntiEspState::new, LOGGER);
        ANTI_SEED_CRACKER = loadAndWarnAntiSeedCracker(dataDir, true);

        AUTO_BAN_ENGINE = new AutoBanEngine(
            AUTO_BAN_CONFIG,
            dataDir,
            LOGGER::warn,
            MlAntiCheatFabric::executePermanentBan
        );

        InferenceEngine model = ModelLoader.load(
            dataDir,
            MlAntiCheatFabric.class.getClassLoader(),
            LOGGER::info
        );

        ENGINE = new AsyncAntiCheatEngine(
            model,
            CONFIG,
            dataDir,
            LOGGER::warn,
            MlAntiCheatFabric::handleAlert,
            MlAntiCheatFabric::handlePunish
        );

        ServerLifecycleEvents.SERVER_STARTED.register(srv -> SERVER = srv);
        ServerLifecycleEvents.SERVER_STOPPING.register(srv -> {
            ANTI_ESP_CONTROLLER.clear();
            if (ENGINE != null) ENGINE.close();
            SERVER = null;
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer sp = handler.player;
            UUID id = sp.getUUID();
            // Retain non-stale AutoBan evidence across relogs (wipes only on unban/pardon/clear/decay)
            if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.onPlayerJoin(id, sp.getGameProfile().name());
            if (ANTI_ESP != null) ANTI_ESP.removePlayer(id);
            ENGINE.remove(id);
            PlayerTelemetryState st = ENGINE.getOrCreate(id, sp.getGameProfile().name());
            st.onTeleportOrReset(sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), 40);
            if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.grantPlayerGrace(id, 4_000L, System.currentTimeMillis());
            if (sp.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                ALERT_SUBSCRIBERS.add(id);
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            ALERT_SUBSCRIBERS.remove(id);
            EXEMPT_GAMEMODE_PLAYERS.remove(id);
            if (ANTI_ESP != null) ANTI_ESP.removePlayer(id);
            if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.removePlayer(id);
            ENGINE.remove(id);
        });

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            PlayerTelemetryState st = ENGINE.getOrCreate(newPlayer.getUUID(), newPlayer.getGameProfile().name());
            st.onTeleportOrReset(newPlayer.getX(), newPlayer.getY(), newPlayer.getZ(), newPlayer.getYRot(), newPlayer.getXRot(), 40);
            if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.grantPlayerGrace(newPlayer.getUUID(), 4_000L, System.currentTimeMillis());
        });

        ServerTickEvents.END_SERVER_TICK.register(MlAntiCheatFabric::tickAllPlayers);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(
                Commands.literal("mlac")
                    .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)))
                    .then(Commands.literal("alerts").executes(ctx -> {
                        ServerPlayer sp = ctx.getSource().getPlayer();
                        if (sp != null) {
                            UUID id = sp.getUUID();
                            if (ALERT_SUBSCRIBERS.remove(id)) {
                                ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Alerts disabled."), false);
                            } else {
                                ALERT_SUBSCRIBERS.add(id);
                                ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Alerts enabled."), false);
                            }
                        } else {
                            ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Console always receives alerts."), false);
                        }
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(Commands.literal("record")
                        .then(Commands.argument("mode", StringArgument.word())
                            .executes(ctx -> {
                                ServerPlayer sp = ctx.getSource().getPlayer();
                                if (sp == null) {
                                    ctx.getSource().sendFailure(Component.literal("[MLAC] Usage: /mlac record <player> <legit|cheat|stop>"));
                                    return 0;
                                }
                                String mode = StringArgument.getString(ctx, "mode").toLowerCase(Locale.ROOT);
                                return setRecording(ctx.getSource(), sp, mode);
                            })
                            .then(Commands.argument("target", StringArgument.word())
                                .executes(ctx -> {
                                    String first = StringArgument.getString(ctx, "mode");
                                    String second = StringArgument.getString(ctx, "target").toLowerCase(Locale.ROOT);
                                    ServerPlayer target = ctx.getSource().getServer().getPlayerList().getPlayerByName(first);
                                    if (target == null) {
                                        ctx.getSource().sendFailure(Component.literal("[MLAC] Player not found: " + first));
                                        return 0;
                                    }
                                    return setRecording(ctx.getSource(), target, second);
                                }))))
                    .then(Commands.literal("pardon")
                        .then(Commands.argument("target", StringArgument.word())
                            .suggests(net.minecraft.commands.suggestions.SuggestionProviders.serverOnly(
                                (srv, ctx, b) -> net.minecraft.commands.suggestions.SuggestionContext.suggest(
                                    srv.getPlayerList().getBans().getUserList(), b
                                )
                            ))
                            .executes(ctx -> {
                                String raw = StringArgument.getString(ctx, "target");
                                MinecraftServer srv = ctx.getSource().getServer();
                                var bans = srv.getPlayerList().getBans();
                                java.util.List<NameAndId> matched = new java.util.ArrayList<>();
                                UUID parsedId = null;
                                try {
                                    parsedId = UUID.fromString(raw);
                                } catch (IllegalArgumentException ignored) {}
                                for (var entry : bans.getEntries()) {
                                    NameAndId user = entry.getUser();
                                    if (user == null) continue;
                                    if ((parsedId != null && parsedId.equals(user.id()))
                                        || (user.name() != null && user.name().equalsIgnoreCase(raw))) {
                                        matched.add(user);
                                    }
                                }
                                if (matched.isEmpty()) {
                                    UUID fallbackId = resolvePlayerId(srv, raw);
                                    boolean cleared = fallbackId != null && clearAllPlayerData(fallbackId);
                                    if (cleared) {
                                        ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Player was not in banned-players.json, but cleared anti-cheat data for " + raw + " (" + fallbackId + ")."), false);
                                        return Command.SINGLE_SUCCESS;
                                    }
                                    ctx.getSource().sendFailure(Component.literal("[MLAC] No ban entry found matching '" + raw + "' (try their UUID from banned-players.json)."));
                                    return 0;
                                }
                                for (NameAndId user : matched) {
                                    bans.remove(user);
                                    clearAllPlayerData(user.id());
                                }
                                try {
                                    bans.save();
                                } catch (IOException ignored) {}
                                String summary = matched.stream()
                                    .map(u -> u.name() + " (" + u.id() + ")")
                                    .collect(java.util.stream.Collectors.joining(", "));
                                ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Unbanned and cleared all anti-cheat state for: " + summary), false);
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("clear")
                        .then(Commands.argument("target", StringArgument.word())
                            .executes(ctx -> {
                                String raw = StringArgument.getString(ctx, "target");
                                UUID id = resolvePlayerId(ctx.getSource().getServer(), raw);
                                if (id == null) {
                                    ctx.getSource().sendFailure(Component.literal("[MLAC] Could not resolve player or UUID: " + raw));
                                    return 0;
                                }
                                clearAllPlayerData(id);
                                ctx.getSource().sendSuccess(() -> Component.literal("[MLAC] Cleared all anti-cheat state and evidence for " + raw + " (" + id + ")."), false);
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("reload").executes(ctx -> {
                        reloadAllConfigs(dataDir);
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "[MLAC] Config reloaded (autoban=" + (AUTO_BAN_CONFIG.enabled ? AUTO_BAN_CONFIG.resolvedMode() : "OFF")
                                + ", antiesp=" + ANTI_ESP.enabled
                                + ", antiseedcracker=" + (ANTI_SEED_CRACKER != null && ANTI_SEED_CRACKER.enabled) + ")."
                        ), false);
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(Commands.literal("profile")
                        .then(Commands.argument("target", StringArgument.word())
                            .executes(ctx -> {
                                String raw = StringArgument.getString(ctx, "target");
                                MinecraftServer srv = ctx.getSource().getServer();
                                UUID id = resolvePlayerId(srv, raw);
                                if (id == null) {
                                    ctx.getSource().sendFailure(Component.literal("[MLAC] Could not resolve player or UUID: " + raw));
                                    return 0;
                                }
                                ServerPlayer online = srv.getPlayerList().getPlayer(id);
                                PlayerTelemetryState st = ENGINE.get(id);
                                long nowMs = System.currentTimeMillis();
                                String pingVal = "offline";
                                if (online != null) {
                                    int ka = online.connection.latency();
                                    if (st != null && st.getRttTracker().hasSample()) {
                                        float eff = st.getEffectivePingMs(ka);
                                        pingVal = String.format(Locale.ROOT, "%.0fms (ka=%dms%s)", eff, ka, st.getRttTracker().isSpoofSuspected() ? ", spoof?" : "");
                                    } else {
                                        pingVal = ka + "ms";
                                    }
                                }
                                final String pingStr = pingVal;
                                String mlStr = st != null
                                    ? String.format(
                                        Locale.ROOT,
                                        "rows=%d/%d p=%.2f agg=%.2f buf=%.1f sup=%s rec=%s espBait=%s oreBaits=%d",
                                        st.getFilledRows(), com.mlac.core.FeatureSchema.WINDOW_SIZE,
                                        st.getScorer().getLastWindowProb(), st.getScorer().getLastAggScore(),
                                        st.getScorer().getBuffer(), st.isMlSuppressed(),
                                        st.getRecordLabel() != null ? st.getRecordLabel() : "none",
                                        st.getHoneypotEspTrap().isActive(), st.getHoneypotTrap().activeCount()
                                    )
                                    : "untracked";
                                String evStr = AUTO_BAN_ENGINE != null ? AUTO_BAN_ENGINE.summarizePlayer(id, nowMs) : "off";
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[MLAC] Profile " + raw + " (" + id + ") ping=" + pingStr + "\n  ML: " + mlStr + "\n  Evidence: " + evStr
                                ), false);
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("status").executes(ctx -> {
                        AsyncAntiCheatEngine.StatusSnapshot s = ENGINE.status();
                        float mspt = SERVER != null ? SERVER.getCurrentSmoothedTickTime() : 0f;
                        AutoBanEngine.StatusSnapshot ab = AUTO_BAN_ENGINE.status(System.currentTimeMillis());
                        String msg = String.format(
                            Locale.ROOT,
                            "[MLAC] backend=%s players=%d inferences=%d batches=%d(avg=%.1f,fallbacks=%d) coalesced=%d dropped=%d alerts=%d recorded=%d avg=%.1fus waitMax=%.1fms queue=%d(peak=%d) mspt=%.2f espHidden=%d mode=%s autoban=%s(trig=%d,ban=%d,sup=%d,wave=%d,breaker=%s)",
                            s.backend(), s.trackedPlayers(), s.inferencesRun(), ENGINE.batchesRun(), ENGINE.avgBatchSize(), ENGINE.batchFallbacks(), s.coalescedWindows(), s.droppedWindows(),
                            s.totalAlerts(), s.recordedWindows(), s.avgInferenceMicros(), s.maxWaitMicros() / 1000.0,
                            s.queueDepth(), s.peakQueueDepth(),
                            mspt, ANTI_ESP != null ? ANTI_ESP.totalHiddenPairs() : 0,
                            CONFIG.isPunishEnabled() ? CONFIG.punishmentAction : "ALERT-ONLY",
                            ab.enabled() ? ab.mode() : "OFF",
                            ab.totalBansTriggered(), ab.totalBansExecuted(), ab.totalSuppressedBySafety(),
                            ab.pendingWaveBans(), ab.circuitBreakerTripped() ? "TRIPPED" : "OK"
                        );
                        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                        return Command.SINGLE_SUCCESS;
                    }))
            );
        });

        LOGGER.info("MLAntiCheat Fabric enabled (backend={}, mode={}, autoban={})",
            model.backendName(),
            CONFIG.isPunishEnabled() ? CONFIG.punishmentAction : "ALERT-ONLY",
            AUTO_BAN_CONFIG.enabled ? AUTO_BAN_CONFIG.resolvedMode() : "OFF");
    }

    private static void tickAllPlayers(MinecraftServer server) {
        if (ENGINE == null) return;
        float mspt = server.getCurrentSmoothedTickTime();
        long tickNowMs = System.currentTimeMillis();
        if (AUTO_BAN_ENGINE != null) {
            AUTO_BAN_ENGINE.observeServerMspt(mspt, tickNowMs);
            AUTO_BAN_ENGINE.pollDueWaveBans(tickNowMs);
            if (++EVIDENCE_EVICT_COUNTER >= 1200) {
                EVIDENCE_EVICT_COUNTER = 0;
                AUTO_BAN_ENGINE.evictStaleEvidence(tickNowMs);
            }
        }
        int stride = CONFIG.inferenceStride;

        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            GameType gt = sp.gameMode.getGameModeForPlayer();
            UUID spId = sp.getUUID();
            if (gt == GameType.CREATIVE || gt == GameType.SPECTATOR) {
                EXEMPT_GAMEMODE_PLAYERS.add(spId);
                continue;
            }
            PlayerTelemetryState st = ENGINE.getOrCreate(spId, sp.getGameProfile().name());
            if (EXEMPT_GAMEMODE_PLAYERS.remove(spId)) {
                st.onTeleportOrReset(sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), 30);
                if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.grantPlayerGrace(spId, 3_000L, tickNowMs);
                continue;
            }

            int speedAmp = ampOf(sp.getEffect(MobEffects.SPEED));
            int slowAmp = ampOf(sp.getEffect(MobEffects.SLOWNESS));
            int jumpAmp = ampOf(sp.getEffect(MobEffects.JUMP_BOOST));
            boolean dolphin = sp.getEffect(MobEffects.DOLPHINS_GRACE) != null;
            boolean levitation = sp.getEffect(MobEffects.LEVITATION) != null;
            boolean slowFalling = sp.getEffect(MobEffects.SLOW_FALLING) != null;
            boolean inLiquid = sp.isInWater() || sp.isInLava();
            boolean onClimbable = sp.onClimbable();
            boolean isGliding = sp.isFallFlying() || sp.isAutoSpinAttack();
            boolean isVehicle = sp.isPassenger();
            boolean inSpecialBlock = sp.getInBlockState().is(Blocks.COBWEB)
                || sp.getInBlockState().is(Blocks.POWDER_SNOW)
                || sp.getInBlockState().is(Blocks.SCAFFOLDING);
            BlockState onBlock = sp.getBlockStateOn();
            boolean onBounceOrSticky = onBlock.is(Blocks.SLIME_BLOCK)
                || onBlock.is(Blocks.HONEY_BLOCK)
                || onBlock.is(BlockTags.BEDS);
            boolean allowFlight = sp.getAbilities().mayfly || sp.getAbilities().flying;
            float speedMod = TargetMath.speedModifier(speedAmp, slowAmp, sp.isSprinting(), dolphin);
            float jumpMod = jumpAmp >= 0 ? (jumpAmp + 1f) : 0f;
            long tickNowNs = System.nanoTime();
            if (st.getRttTracker().shouldSendPing(tickNowNs)) {
                sp.connection.send(new ClientboundPingPacket(st.getRttTracker().recordPingSent(tickNowNs)));
            }
            float pingMs = st.getEffectivePingMs(sp.connection.latency());
            long monoNowMs = PhysicsState.monotonicMs(tickNowNs);

            if (hasLungeSpear(sp)) {
                st.markLungeSpearHeld(monoNowMs);
            }

            if (inSpecialBlock || onBounceOrSticky) {
                st.getPhysics().grantGrace(18);
                if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.grantPlayerGrace(sp.getUUID(), 1_500L, tickNowMs);
            }

            // Deterministic server-verified ground check (defeats NoFall & catches Fly/Hover immediately)
            ServerLevel level = sp.level();
            AABB groundProbe = sp.getBoundingBox().inflate(0.25, 0.0, 0.25).move(0.0, -0.55, 0.0);
            boolean serverGround = !level.noCollision(sp, groundProbe);
            boolean clientGround = st.getLastClientOnGround();
            long nowMs = monoNowMs;

            // MC 26.4.1 authoritative impulse state (Wind Burst, Wind Charge, Spear Lunge, Mace smash)
            boolean serverImpulse = sp.isIgnoringFallDamageFromCurrentImpulse() || sp.isInPostImpulseGraceTime();
            st.setServerImpulseActive(serverImpulse, serverGround);
            PhysicsState.CheckAction act = st.getPhysics().tick(
                PHYSICS_CONFIG,
                sp.getX(), sp.getY(), sp.getZ(),
                clientGround, serverGround,
                inLiquid, onClimbable, isGliding, isVehicle,
                allowFlight, levitation, slowFalling,
                speedAmp, jumpAmp,
                sp.hurtTime > 0,
                pingMs, mspt,
                nowMs
            );
            if (act.alertDetail() != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), act.alertDetail(), pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, act.alertDetail(), pingMs, mspt);
            }
            if (act.enforceFallDistance() > 0.0) {
                sp.causeFallDamage(act.enforceFallDistance(), 1.0f, level.damageSources().fall());
            }
            if (act.setback()) {
                sp.teleportTo(act.setbackX(), act.setbackY(), act.setbackZ());
                st.getPhysics().grantGrace(10);
            }

            // Firework-aware deterministic ElytraFly check (catches hover/constant-climb bypasses)
            String elytraAlert = st.getPhysics().checkElytraFly(
                PHYSICS_CONFIG,
                sp.isFallFlying(), sp.isAutoSpinAttack(),
                serverGround, inLiquid, isVehicle, allowFlight, levitation, slowFalling,
                mspt, nowMs
            );
            if (elytraAlert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), elytraAlert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, elytraAlert, pingMs, mspt);
            }
            if (PHYSICS_CONFIG.cancelViolations && st.getPhysics().wasLastElytraViolated()) {
                sp.stopFallFlying();
            }

            // Deterministic NoSlow check (honors MC 26.4.1 DataComponents.USE_EFFECTS so spears/full-speed items never false-flag)
            ItemStack useItem = sp.getUseItem();
            boolean usingItem = sp.isUsingItem() && !useItem.isEmpty();
            UseEffects useEffects = usingItem ? useItem.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT) : UseEffects.DEFAULT;
            String noSlowAlert = st.getPhysics().checkNoSlow(
                PHYSICS_CONFIG,
                usingItem, sp.getTicksUsingItem(),
                serverGround, inLiquid, isGliding, isVehicle,
                speedAmp, pingMs, mspt, nowMs,
                useEffects.speedMultiplier(), useEffects.canSprint()
            );
            if (noSlowAlert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), noSlowAlert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, noSlowAlert, pingMs, mspt);
            }
            if (PHYSICS_CONFIG.cancelViolations && PHYSICS_CONFIG.enableSetback
                && st.getPhysics().wasLastNoSlowViolated() && st.getPhysics().hasSafePos()) {
                sp.teleportTo(st.getPhysics().getSafeX(), st.getPhysics().getSafeY(), st.getPhysics().getSafeZ());
                st.getPhysics().grantGrace(6);
            }

            // Conservative blatant-only Velocity / Anti-KB check (queries world collision only while a KB packet is pending)
            if (st.getPhysics().hasPendingVelocity()) {
                boolean ceilingBlocked = !level.noCollision(sp, sp.getBoundingBox().inflate(0.15, 0.0, 0.15).move(0.0, 0.85, 0.0));
                double vdx = st.getPhysics().getPendingVelDirX();
                double vdz = st.getPhysics().getPendingVelDirZ();
                boolean wallBlocked = (Math.abs(vdx) > 1e-4 || Math.abs(vdz) > 1e-4)
                    && !level.noCollision(sp, sp.getBoundingBox().move(vdx * 0.65, 0.05, vdz * 0.65));
                String velAlert = st.getPhysics().checkVelocity(
                    PHYSICS_CONFIG,
                    sp.getX(), sp.getY(), sp.getZ(),
                    ceilingBlocked, wallBlocked,
                    inLiquid, onClimbable, isGliding, isVehicle,
                    allowFlight, levitation, slowFalling,
                    inSpecialBlock || onBounceOrSticky, sp.isBlocking(),
                    pingMs, mspt, nowMs
                );
                if (velAlert != null) {
                    emitPhysicsAlert(sp.getGameProfile().name(), velAlert, pingMs, mspt);
                    recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, velAlert, pingMs, mspt);
                }
                if (PHYSICS_CONFIG.cancelViolations && st.getPhysics().wasLastVelocityViolated()) {
                    double rvx = st.getPhysics().getLastVelReapplyX();
                    double rvy = st.getPhysics().getLastVelReapplyY();
                    double rvz = st.getPhysics().getLastVelReapplyZ();
                    st.getPhysics().markSkipExpectedVelocity(rvx, rvy, rvz, nowMs);
                    sp.setDeltaMovement(rvx, rvy, rvz);
                    sp.connection.send(new ClientboundSetEntityMotionPacket(sp.getId(), new Vec3(rvx, rvy, rvz)));
                    if (PHYSICS_CONFIG.enableSetback && !ceilingBlocked && !wallBlocked) {
                        double px = Math.max(-1.0, Math.min(1.0, rvx * 1.5));
                        double py = Math.max(0.0, Math.min(0.8, rvy * 0.8));
                        double pz = Math.max(-1.0, Math.min(1.0, rvz * 1.5));
                        if (level.noCollision(sp, sp.getBoundingBox().move(px, py, pz))) {
                            sp.teleportTo(sp.getX() + px, sp.getY() + py, sp.getZ() + pz);
                            st.getPhysics().grantVelocityGrace(16);
                        }
                    }
                }
            }

            // Baritone / automated pathing specialist
            double hSpeed = Math.hypot(sp.getDeltaMovement().x, sp.getDeltaMovement().z);
            String baritoneAlert = st.getBaritoneDetector().tick(
                sp.getX(), sp.getZ(), sp.getYRot(), sp.getXRot(),
                Math.max(hSpeed, Math.hypot(sp.getX() - sp.xo, sp.getZ() - sp.zo)),
                serverGround, inLiquid, isGliding, isVehicle, nowMs
            );
            if (baritoneAlert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), baritoneAlert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.BARITONE, baritoneAlert, pingMs, mspt);
            }

            // Zero-lag Honeypot ESP / KillAura bait entity (strictly buried & occluded behind solid blocks)
            boolean skipEspBait = isGliding || isVehicle || (serverImpulse && !serverGround) || st.isMlSuppressed();
            tickHoneypotEsp(sp, level, st.getHoneypotEspTrap(), nowMs, pingMs, mspt, skipEspBait);

            boolean ready = st.flushTick(
                sp.getX(), sp.getY(), sp.getZ(),
                sp.getYRot(), sp.getXRot(),
                clientGround,
                inLiquid, onClimbable, isGliding, isVehicle,
                sp.isSprinting(),
                sp.isShiftKeyDown(),
                speedMod, jumpMod,
                pingMs, mspt,
                levitation, slowFalling, inSpecialBlock || onBounceOrSticky, sp.hurtTime > 0,
                usingItem, useEffects.speedMultiplier(), st.getPhysics().getPendingVelMag(),
                stride
            );
            if (ready) {
                ENGINE.submitWindow(st, st.copyWindow(), pingMs, mspt);
            } else if (st.shouldRecordSuppressedWindow(stride)) {
                ENGINE.submitRecordOnly(st, st.copyWindow(), pingMs, mspt);
            }
        }

        // Distance-gated Anti-ESP via vanilla broadcastToPlayer + TrackedEntity.updatePlayer
        if (ANTI_ESP != null && ANTI_ESP.enabled && ++ANTI_ESP_TICK_COUNTER >= Math.max(1, ANTI_ESP.checkIntervalTicks)) {
            ANTI_ESP_TICK_COUNTER = 0;
            ANTI_ESP_CONTROLLER.update(server, ANTI_ESP);
        }
    }

    public static String oreFamilyForBlock(BlockState bs) {
        if (bs.is(Blocks.DIAMOND_ORE) || bs.is(Blocks.DEEPSLATE_DIAMOND_ORE)) return "diamond";
        if (bs.is(Blocks.IRON_ORE) || bs.is(Blocks.DEEPSLATE_IRON_ORE)) return "iron";
        if (bs.is(Blocks.GOLD_ORE) || bs.is(Blocks.DEEPSLATE_GOLD_ORE)) return "gold";
        if (bs.is(Blocks.REDSTONE_ORE) || bs.is(Blocks.DEEPSLATE_REDSTONE_ORE)) return "redstone";
        if (bs.is(Blocks.LAPIS_ORE) || bs.is(Blocks.DEEPSLATE_LAPIS_ORE)) return "lapis";
        if (bs.is(Blocks.COPPER_ORE) || bs.is(Blocks.DEEPSLATE_COPPER_ORE)) return "copper";
        if (bs.is(Blocks.EMERALD_ORE) || bs.is(Blocks.DEEPSLATE_EMERALD_ORE)) return "emerald";
        if (bs.is(Blocks.COAL_ORE) || bs.is(Blocks.DEEPSLATE_COAL_ORE)) return "coal";
        if (bs.is(Blocks.ANCIENT_DEBRIS)) return "ancient_debris";
        if (bs.is(Blocks.NETHER_GOLD_ORE)) return "nether_gold";
        if (bs.is(Blocks.NETHER_QUARTZ_ORE)) return "nether_quartz";
        return null;
    }

    private static void tickHoneypotEsp(ServerPlayer sp, ServerLevel level, HoneypotEspTrap trap, long nowMs, float pingMs, float mspt, boolean skipBait) {
        int expiredId = trap.pollExpired(nowMs);
        if (expiredId >= 0) {
            sp.connection.send(new ClientboundRemoveEntitiesPacket(expiredId));
        }
        if (trap.isActive()) {
            if (skipBait || trap.distanceSq(sp.getX(), sp.getY(), sp.getZ()) < 64.0 || !isBaitOccluded(sp, level, trap)) {
                int removedId = trap.forceClear();
                if (removedId >= 0) {
                    sp.connection.send(new ClientboundRemoveEntitiesPacket(removedId));
                }
                return;
            }
            Vec3 eye = sp.getEyePosition();
            String alert = trap.onTickAim(eye.x, eye.y, eye.z, sp.getYRot(), sp.getXRot());
            if (alert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), alert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.HONEYPOT_ESP_STARE, alert, pingMs, mspt);
            }
            float[] idleLook = trap.maybeNextIdleLook(nowMs);
            if (idleLook != null) {
                byte yRot = (byte) (idleLook[0] * 256.0F / 360.0F);
                byte xRot = (byte) (idleLook[1] * 256.0F / 360.0F);
                sp.connection.send(new ClientboundMoveEntityPacket.Rot(trap.getEntityId(), yRot, xRot, true));
                sendBaitHeadRotation(sp, trap.getEntityId(), yRot);
            }
            return;
        }
        if (skipBait || ANTI_ESP == null || !ANTI_ESP.enabled || !trap.canSpawn(nowMs)) return;

        // Prefer occluded air pockets (defeats isInsideWall() cheat filters), falling back to solid occlusion
        HoneypotEspTrap.SpawnCandidate chosen = null;
        for (int attempt = 0; attempt < 14; attempt++) {
            HoneypotEspTrap.SpawnCandidate cand = HoneypotEspTrap.randomSpawnCandidate(
                sp.getX(), sp.getY(), sp.getZ(), sp.getYRot()
            );
            if (isOccludedAirPocket(sp, level, cand.x(), cand.y(), cand.z())) {
                chosen = cand;
                break;
            }
        }
        if (chosen == null) {
            for (int attempt = 0; attempt < 6; attempt++) {
                HoneypotEspTrap.SpawnCandidate cand = HoneypotEspTrap.randomSpawnCandidate(
                    sp.getX(), sp.getY(), sp.getZ(), sp.getYRot()
                );
                if (isBaitOccluded(sp, level, cand.x(), cand.y(), cand.z())) {
                    chosen = cand;
                    break;
                }
            }
        }
        if (chosen == null) return;

        int fakeId = HoneypotEspTrap.allocateEntityIdNear(sp.getId(), id -> level.getEntity(id) != null);
        UUID fakeUuid = UUID.randomUUID();
        net.minecraft.world.entity.EntityType<?> fakeType = pickRandomBaitType();
        double aimHeight = fakeType == EntityTypes.ENDERMAN ? 1.8 : (fakeType == EntityTypes.SPIDER ? 0.6 : 1.2);
        sp.connection.send(new ClientboundAddEntityPacket(
            fakeId, fakeUuid, chosen.x(), chosen.y(), chosen.z(),
            chosen.pitch(), chosen.yaw(), fakeType, 0, Vec3.ZERO, chosen.yaw()
        ));
        sendBaitEquipment(sp, fakeId, fakeType);
        trap.recordSpawnRandomized(fakeId, fakeUuid, chosen.x(), chosen.y(), chosen.z(), nowMs, aimHeight);
    }

    private static void sendBaitHeadRotation(ServerPlayer sp, int entityId, byte yHeadRot) {
        io.netty.buffer.ByteBuf raw = io.netty.buffer.Unpooled.buffer(8);
        try {
            net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(raw);
            buf.writeVarInt(entityId);
            buf.writeByte(yHeadRot);
            ClientboundRotateHeadPacket pkt = ClientboundRotateHeadPacket.STREAM_CODEC.decode(buf);
            sp.connection.send(pkt);
        } catch (Throwable t) {
            long n = HEAD_ROT_FAILURES.incrementAndGet();
            if (n == 1L || (n % 1000L) == 0L) {
                LOGGER.warn("[MLAC] Bait head-rotation packet encode failed ({}x): {}: {}", n, t.getClass().getSimpleName(), t.getMessage());
            }
        } finally {
            raw.release();
        }
    }

    private static void sendBaitEquipment(ServerPlayer sp, int entityId, net.minecraft.world.entity.EntityType<?> type) {
        java.util.List<com.mojang.datafixers.util.Pair<EquipmentSlot, ItemStack>> eq = null;
        if (type == EntityTypes.SKELETON) {
            eq = java.util.List.of(com.mojang.datafixers.util.Pair.of(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW)));
        } else if (type == EntityTypes.ZOMBIE || type == EntityTypes.HUSK || type == EntityTypes.ZOMBIE_VILLAGER) {
            int roll = java.util.concurrent.ThreadLocalRandom.current().nextInt(4);
            if (roll == 0) {
                eq = java.util.List.of(com.mojang.datafixers.util.Pair.of(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET)));
            } else if (roll == 1) {
                eq = java.util.List.of(com.mojang.datafixers.util.Pair.of(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD)));
            }
        }
        if (eq != null) {
            sp.connection.send(new ClientboundSetEquipmentPacket(entityId, eq));
        }
    }

    private static boolean isOccludedAirPocket(ServerPlayer sp, ServerLevel level, double tx, double ty, double tz) {
        BlockPos feetPos = BlockPos.containing(tx, ty + 0.2, tz);
        BlockPos headPos = BlockPos.containing(tx, ty + 1.5, tz);
        BlockPos floorPos = BlockPos.containing(tx, ty - 0.5, tz);
        if (level.getBlockState(feetPos).canOcclude() || level.getBlockState(headPos).canOcclude()) {
            return false;
        }
        if (!level.getBlockState(floorPos).canOcclude()) {
            return false;
        }
        return isBaitOccluded(sp, level, tx, ty, tz);
    }

    public static void restoreNeighborBaitsForOthers(ServerPlayer breaker, BlockPos brokenPos) {
        if (ENGINE == null || breaker == null || brokenPos == null) return;
        ServerLevel level = breaker.level();
        UUID breakerId = breaker.getUUID();
        int bx = brokenPos.getX(), by = brokenPos.getY(), bz = brokenPos.getZ();
        for (ServerPlayer other : level.players()) {
            if (other.getUUID().equals(breakerId)) continue;
            PlayerTelemetryState ost = ENGINE.get(other.getUUID());
            if (ost == null) continue;
            var restore = ost.getHoneypotTrap().onNeighborExposed(bx, by, bz);
            if (!restore.isEmpty()) {
                for (int[] rp : restore) {
                    BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                    other.connection.send(new ClientboundBlockUpdatePacket(restorePos, level.getBlockState(restorePos)));
                }
            }
        }
    }

    private static net.minecraft.world.entity.EntityType<?> pickRandomBaitType() {
        return switch (java.util.concurrent.ThreadLocalRandom.current().nextInt(7)) {
            case 0 -> EntityTypes.ZOMBIE;
            case 1 -> EntityTypes.SKELETON;
            case 2 -> EntityTypes.CREEPER;
            case 3 -> EntityTypes.SPIDER;
            case 4 -> EntityTypes.ENDERMAN;
            case 5 -> EntityTypes.HUSK;
            default -> EntityTypes.ZOMBIE_VILLAGER;
        };
    }

    public static boolean isBaitOccluded(ServerPlayer sp, ServerLevel level, HoneypotEspTrap trap) {
        return isBaitOccluded(sp, level, trap.getX(), trap.getY(), trap.getZ());
    }

    private static boolean isBaitOccluded(ServerPlayer sp, ServerLevel level, double tx, double ty, double tz) {
        Vec3 vEye = sp.getEyePosition();
        Vec3 tEye = new Vec3(tx, ty + 1.6, tz);
        Vec3 tFeet = new Vec3(tx, ty + 0.3, tz);
        return level.clip(new ClipContext(vEye, tEye, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, sp)).getType() == HitResult.Type.BLOCK
            && level.clip(new ClipContext(vEye, tFeet, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, sp)).getType() == HitResult.Type.BLOCK;
    }

    private static boolean clearAllPlayerData(UUID id) {
        boolean cleared = AUTO_BAN_ENGINE != null && AUTO_BAN_ENGINE.clearPlayer(id);
        if (ANTI_ESP != null) ANTI_ESP.removePlayer(id);
        if (ENGINE != null) ENGINE.remove(id);
        return cleared;
    }

    private static UUID resolvePlayerId(MinecraftServer srv, String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {}
        ServerPlayer online = srv.getPlayerList().getPlayerByName(raw);
        if (online != null) return online.getUUID();
        var cached = srv.services().nameToIdCache().get(raw);
        return cached.map(NameAndId::id).orElse(null);
    }

    private static boolean hasLungeSpear(ServerPlayer sp) {
        ServerLevel level = sp.level();
        return isLungeSpear(sp.getMainHandItem(), level) || isLungeSpear(sp.getOffhandItem(), level);
    }

    private static boolean isLungeSpear(ItemStack stack, ServerLevel level) {
        if (stack == null || stack.isEmpty() || !stack.has(DataComponents.PIERCING_WEAPON)) {
            return false;
        }
        var lunge = level.registryAccess()
            .lookupOrThrow(Registries.ENCHANTMENT)
            .get(Enchantments.LUNGE)
            .orElse(null);
        return lunge != null && EnchantmentHelper.getItemEnchantmentLevel(lunge, stack) > 0;
    }

    private static int ampOf(MobEffectInstance inst) {
        return inst != null ? inst.getAmplifier() : -1;
    }

    private static int setRecording(net.minecraft.commands.CommandSourceStack src, ServerPlayer target, String mode) {
        PlayerTelemetryState st = ENGINE.getOrCreate(target.getUUID(), target.getGameProfile().name());
        if (mode.equals("stop") || mode.equals("off")) {
            st.setRecordLabel(null);
            ENGINE.flushRecordWriters();
            src.sendSuccess(() -> Component.literal("[MLAC] Stopped recording " + target.getName().getString() + "."), false);
        } else if (mode.equals("legit") || mode.equals("cheat")) {
            st.setRecordLabel(mode);
            src.sendSuccess(() -> Component.literal("[MLAC] Recording " + target.getName().getString() + " as '" + mode + "'."), false);
        } else {
            src.sendFailure(Component.literal("[MLAC] Usage: /mlac record [player] <legit|cheat|stop>"));
            return 0;
        }
        return Command.SINGLE_SUCCESS;
    }

    public static void emitPhysicsAlert(String playerName, String detail, float pingMs, float mspt) {
        String text = String.format(
            Locale.ROOT,
            "[MLAC] %s flagged [PHYSICS:%s] ping=%.0fms mspt=%.1fms",
            playerName, detail, pingMs, mspt
        );
        LOGGER.warn(text);
        MinecraftServer srv = SERVER;
        if (srv != null) {
            Component comp = Component.literal(text);
            for (UUID id : ALERT_SUBSCRIBERS) {
                ServerPlayer staff = srv.getPlayerList().getPlayer(id);
                if (staff != null && staff.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                    staff.sendSystemMessage(comp);
                }
            }
        }
    }

    private static void handleAlert(AlertEvent ev) {
        String text = String.format(
            Locale.ROOT,
            "[MLAC] %s flagged [%s] p=%.2f agg=%.2f buf=%.1f ping=%.0fms mspt=%.1fms",
            ev.playerName(), ev.category(), ev.windowProb(), ev.aggScore(), ev.buffer(), ev.pingMs(), ev.serverMspt()
        );
        LOGGER.warn(text);
        MinecraftServer srv = SERVER;
        if (srv != null) {
            Component comp = Component.literal(text);
            srv.execute(() -> {
                for (UUID id : ALERT_SUBSCRIBERS) {
                    ServerPlayer staff = srv.getPlayerList().getPlayer(id);
                    if (staff != null && staff.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                        staff.sendSystemMessage(comp);
                    }
                }
            });
        }
    }

    public static void recordBanSignal(UUID playerId, String playerName, AutoBanEngine.SignalType type, String detail, float pingMs, float mspt) {
        if (AUTO_BAN_ENGINE == null || SERVER == null) return;
        int online = SERVER.getPlayerList().getPlayerCount();
        AUTO_BAN_ENGINE.recordSignal(playerId, playerName, type, detail, pingMs, mspt, online, System.currentTimeMillis());
    }

    private static void executePermanentBan(AutoBanEngine.BanDecision dec) {
        MinecraftServer srv = SERVER;
        if (srv == null) return;
        srv.execute(() -> {
            String reason = AUTO_BAN_CONFIG.banMessage;
            NameAndId entry = new NameAndId(dec.playerId(), dec.playerName());
            srv.getPlayerList().getBans().add(new UserBanListEntry(entry, null, "MLAntiCheat", null, reason));
            LOGGER.warn(
                "[MLAC] [PERMA-BAN] Permanently banned {} ({}) [{}]: {}",
                dec.playerName(), dec.playerId(), dec.tier(), dec.reason()
            );
            ServerPlayer target = srv.getPlayerList().getPlayer(dec.playerId());
            if (target != null) {
                target.connection.disconnect(Component.literal(reason));
            }
        });
    }

    private static void handlePunish(AlertEvent ev) {
        if (!CONFIG.isPunishEnabled()) return;
        if (CONFIG.punishmentAction.equalsIgnoreCase("KICK")) {
            MinecraftServer srv = SERVER;
            if (srv != null) {
                srv.execute(() -> {
                    ServerPlayer target = srv.getPlayerList().getPlayer(ev.playerId());
                    if (target != null) {
                        target.connection.disconnect(Component.literal("Disconnected by anti-cheat (anomalous behavior detected)."));
                    }
                });
            }
            return;
        }
        String detail = String.format(Locale.ROOT, "ML[%s] p=%.2f agg=%.2f buf=%.1f", ev.category(), ev.windowProb(), ev.aggScore(), ev.buffer());
        recordBanSignal(ev.playerId(), ev.playerName(), AutoBanEngine.SignalType.ML, detail, ev.pingMs(), ev.serverMspt());
    }

    private static void reloadAllConfigs(Path dataDir) {
        CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "config.json", ScoringConfig.class, ScoringConfig::new, LOGGER);
        PHYSICS_CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "physics.json", PhysicsConfig.class, PhysicsConfig::new, LOGGER);
        AUTO_BAN_CONFIG = FabricConfigLoader.loadOrCreate(dataDir, "autoban.json", AutoBanConfig.class, AutoBanConfig::new, LOGGER);
        AntiEspState reloadedEsp = FabricConfigLoader.loadOrCreate(dataDir, "antiesp.json", AntiEspState.class, AntiEspState::new, LOGGER);
        if (ANTI_ESP != null) {
            boolean wasEnabled = ANTI_ESP.enabled;
            if (wasEnabled && !reloadedEsp.enabled) {
                ANTI_ESP_CONTROLLER.revealAllAndClear(SERVER, ANTI_ESP);
            }
            ANTI_ESP.enabled = reloadedEsp.enabled;
            ANTI_ESP.minDistance = reloadedEsp.minDistance;
            ANTI_ESP.maxCheckDistance = reloadedEsp.maxCheckDistance;
            ANTI_ESP.checkIntervalTicks = reloadedEsp.checkIntervalTicks;
            ANTI_ESP.hideConfirmStreak = reloadedEsp.hideConfirmStreak;
            ANTI_ESP.maxRaycastsPerUpdate = reloadedEsp.maxRaycastsPerUpdate;
        } else {
            ANTI_ESP = reloadedEsp;
        }
        if (ENGINE != null) ENGINE.setConfig(CONFIG);
        if (AUTO_BAN_ENGINE != null) AUTO_BAN_ENGINE.setConfig(AUTO_BAN_CONFIG);
        ANTI_SEED_CRACKER = loadAndWarnAntiSeedCracker(dataDir, false);
    }

    private static AntiSeedCrackerConfig loadAndWarnAntiSeedCracker(Path dataDir, boolean startup) {
        AntiSeedCrackerConfig prev = ANTI_SEED_CRACKER;
        AntiSeedCrackerConfig cfg = FabricConfigLoader.loadOrCreate(
            dataDir,
            "antiseedcracker.json",
            AntiSeedCrackerConfig.class,
            AntiSeedCrackerConfig::new,
            LOGGER
        );
        if (!cfg.enabled) {
            ANTI_SEED_CRACKER_RUNTIME = null;
            if (!startup && prev != null && prev.enabled) {
                LOGGER.warn("[MLAC] Anti-SeedCracker was disabled in config — restart the server for cached structure states to update.");
            }
            return cfg;
        }
        boolean generatedSecret = false;
        if (cfg.secretSeed == 0L) {
            cfg.secretSeed = AntiSeedCrackerConfig.generateNonZeroSecret();
            FabricConfigLoader.save(dataDir, "antiseedcracker.json", cfg, LOGGER);
            generatedSecret = true;
        }
        ANTI_SEED_CRACKER_RUNTIME = cfg.toRuntimeSeeds();
        boolean needsRestartNotice = !startup && (prev == null || !prev.enabled || prev.secretSeed != cfg.secretSeed);
        int warnNum = startup ? AntiSeedCrackerConfig.consumeStartupWarning(dataDir) : 0;
        if (warnNum <= 0 && !generatedSecret && !needsRestartNotice) {
            return cfg;
        }
        LOGGER.warn("================================================================");
        if (warnNum > 0) {
            LOGGER.warn("[MLAC] WARNING ({}/{}): Built-in Anti-SeedCracker engine is ENABLED.",
                warnNum, AntiSeedCrackerConfig.MAX_STARTUP_WARNINGS);
            LOGGER.warn("[MLAC] Active modules: features={}, structures={}, slime={}, endSpikes={}",
                cfg.randomizeFeatureSeeds, cfg.randomizeStructureSeeds, cfg.randomizeSlimeChunkSeed, cfg.randomizeEndSpikes);
            LOGGER.warn("[MLAC] It ONLY protects newly generated chunks and breaks vanilla");
            LOGGER.warn("[MLAC] seed parity (e.g. Chunkbase). Do NOT delete or change");
            LOGGER.warn("[MLAC] secretSeed in config/mlac/antiseedcracker.json on a live world.");
            if (warnNum == AntiSeedCrackerConfig.MAX_STARTUP_WARNINGS) {
                LOGGER.warn("[MLAC] Future startup warnings will now be silenced (limit reached).");
            }
        }
        if (generatedSecret) {
            LOGGER.warn("[MLAC] Generated and persisted a new secretSeed in config/mlac/antiseedcracker.json.");
        }
        if (needsRestartNotice) {
            LOGGER.warn("[MLAC] RESTART REQUIRED: Restart the server so stronghold rings and");
            LOGGER.warn("[MLAC] chunk-generator caches pick up the updated Anti-SeedCracker config.");
        }
        LOGGER.warn("================================================================");
        return cfg;
    }
}
