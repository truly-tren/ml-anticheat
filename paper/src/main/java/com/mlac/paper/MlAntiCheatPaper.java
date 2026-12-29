package com.mlac.paper;

import com.mlac.core.AlertEvent;
import com.mlac.core.AntiEspState;
import com.mlac.core.AntiSeedCrackerConfig;
import com.mlac.core.AsyncAntiCheatEngine;
import com.mlac.core.AutoBanConfig;
import com.mlac.core.AutoBanEngine;
import com.mlac.core.HoneypotEspTrap;
import com.mlac.core.HoneypotOreTrap;
import com.mlac.core.InferenceEngine;
import com.mlac.core.MiningBehaviorTracker;
import com.mlac.core.ModelLoader;
import com.mlac.core.PaperSeedConfigPatcher;
import com.mlac.core.PhysicsConfig;
import com.mlac.core.PhysicsState;
import com.mlac.core.PlayerTelemetryState;
import com.mlac.core.ScoringConfig;
import com.mlac.core.TargetMath;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.item.component.UseEffects;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * PaperMC 26.4.1 ML Behavioral Anti-Cheat plugin.
 * Hooks raw Mojang-mapped NMS packets via ChannelInitializeListenerHolder (read-only)
 * and runs ONNX Runtime (or pure-Java fallback) inference off the main server thread.
 */
public final class MlAntiCheatPaper extends JavaPlugin implements Listener {
    private static final Key LISTENER_KEY = Key.key("mlac", "packet_tap");
    private static final String HANDLER_NAME = "mlac_packet_tap";

    private AsyncAntiCheatEngine engine;
    private ScoringConfig scoringConfig;
    private PhysicsConfig physicsConfig;
    private AutoBanConfig autoBanConfig;
    private AutoBanEngine autoBanEngine;
    private AntiEspState antiEsp;
    private AntiSeedCrackerConfig antiSeedCrackerConfig;
    private PaperAntiEspController antiEspController;
    private org.apache.logging.log4j.core.Filter standingOnAirLogFilter;
    private int antiEspTickCounter = 0;
    private int evidenceEvictCounter = 0;
    private final java.util.concurrent.atomic.AtomicLong nettyTapFailures = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong HEAD_ROT_FAILURES = new java.util.concurrent.atomic.AtomicLong();
    private final Set<UUID> alertSubscribers = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        installStandingOnAirLogFilter();
        this.scoringConfig = PaperConfigLoader.loadScoring(getConfig());
        this.physicsConfig = PaperConfigLoader.loadPhysics(getConfig());
        this.autoBanConfig = PaperConfigLoader.loadAutoBan(getConfig());
        this.antiEsp = PaperConfigLoader.loadAntiEsp(getConfig());
        this.antiSeedCrackerConfig = PaperConfigLoader.loadAntiSeedCracker(getConfig());
        applyAntiSeedCracker(true);
        this.antiEspController = new PaperAntiEspController(this);

        this.autoBanEngine = new AutoBanEngine(
            autoBanConfig,
            getDataFolder().toPath(),
            msg -> getLogger().warning(msg),
            this::executePermanentBan
        );

        InferenceEngine model = ModelLoader.load(
            getDataFolder().toPath(),
            getClassLoader(),
            msg -> getLogger().info(msg)
        );

        this.engine = new AsyncAntiCheatEngine(
            model,
            scoringConfig,
            getDataFolder().toPath(),
            msg -> getLogger().warning(msg),
            this::handleAlert,
            this::handlePunish
        );

        getServer().getPluginManager().registerEvents(this, this);

        // Register read-only Netty tap for all incoming connections
        ChannelInitializeListenerHolder.addListener(LISTENER_KEY, this::attachPacketTap);
        // Attach to already-connected players if reloaded
        for (Player p : Bukkit.getOnlinePlayers()) {
            ServerPlayer sp = ((CraftPlayer) p).getHandle();
            attachPacketTap(sp.connection.connection.channel);
        }

        // Flush telemetry once per server tick on the main thread (O(1) primitives, zero allocations)
        Bukkit.getScheduler().runTaskTimer(this, this::tickAllPlayers, 1L, 1L);

        // Register /mlac commands via Paper Brigadier lifecycle
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register(
                Commands.literal("mlac")
                    .requires(src -> src.getSender().hasPermission("mlac.admin"))
                    .then(Commands.literal("alerts").executes(ctx -> {
                        if (ctx.getSource().getSender() instanceof Player p) {
                            UUID id = p.getUniqueId();
                            if (alertSubscribers.remove(id)) {
                                p.sendMessage(Component.text("[MLAC] Alerts disabled.", NamedTextColor.YELLOW));
                            } else {
                                alertSubscribers.add(id);
                                p.sendMessage(Component.text("[MLAC] Alerts enabled.", NamedTextColor.GREEN));
                            }
                        } else {
                            ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Console always receives alerts.", NamedTextColor.GRAY));
                        }
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(Commands.literal("record")
                        .then(Commands.argument("mode", StringArgumentType.word())
                            .suggests((c, b) -> {
                                b.suggest("legit");
                                b.suggest("cheat");
                                b.suggest("stop");
                                return b.buildFuture();
                            })
                            .executes(ctx -> {
                                if (!(ctx.getSource().getSender() instanceof Player p)) {
                                    ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Usage: /mlac record <player> <legit|cheat|stop>", NamedTextColor.RED));
                                    return 0;
                                }
                                String mode = StringArgumentType.getString(ctx, "mode").toLowerCase(Locale.ROOT);
                                return setRecording(ctx.getSource().getSender(), p, mode);
                            })
                            .then(Commands.argument("target", StringArgumentType.word())
                                .executes(ctx -> {
                                    String first = StringArgumentType.getString(ctx, "mode");
                                    String second = StringArgumentType.getString(ctx, "target").toLowerCase(Locale.ROOT);
                                    Player target = Bukkit.getPlayerExact(first);
                                    if (target == null) {
                                        ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Player not found: " + first, NamedTextColor.RED));
                                        return 0;
                                    }
                                    return setRecording(ctx.getSource().getSender(), target, second);
                                }))))
                    .then(Commands.literal("pardon")
                        .then(Commands.argument("target", StringArgumentType.word())
                            .suggests((c, b) -> {
                                MinecraftServer srv = ((CraftServer) Bukkit.getServer()).getServer();
                                for (String name : srv.getPlayerList().getBans().getUserList()) {
                                    b.suggest(name);
                                }
                                return b.buildFuture();
                            })
                            .executes(ctx -> {
                                String raw = StringArgumentType.getString(ctx, "target");
                                MinecraftServer srv = ((CraftServer) Bukkit.getServer()).getServer();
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
                                    UUID fallbackId = resolvePlayerId(raw);
                                    boolean cleared = fallbackId != null && clearAllPlayerData(fallbackId);
                                    if (cleared) {
                                        ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Player was not in banned-players.json, but cleared anti-cheat data for " + raw + " (" + fallbackId + ").", NamedTextColor.YELLOW));
                                        return Command.SINGLE_SUCCESS;
                                    }
                                    ctx.getSource().getSender().sendMessage(Component.text("[MLAC] No ban entry found matching '" + raw + "' (try their UUID from banned-players.json).", NamedTextColor.RED));
                                    return 0;
                                }
                                for (NameAndId user : matched) {
                                    bans.remove(user);
                                    clearAllPlayerData(user.id());
                                }
                                try {
                                    bans.save();
                                } catch (java.io.IOException ignored) {}
                                String summary = matched.stream()
                                    .map(u -> u.name() + " (" + u.id() + ")")
                                    .collect(java.util.stream.Collectors.joining(", "));
                                ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Unbanned and cleared all anti-cheat state for: " + summary, NamedTextColor.GREEN));
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("clear")
                        .then(Commands.argument("target", StringArgumentType.word())
                            .executes(ctx -> {
                                String raw = StringArgumentType.getString(ctx, "target");
                                UUID id = resolvePlayerId(raw);
                                if (id == null) {
                                    ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Could not resolve player or UUID: " + raw, NamedTextColor.RED));
                                    return 0;
                                }
                                clearAllPlayerData(id);
                                ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Cleared all anti-cheat state and evidence for " + raw + " (" + id + ").", NamedTextColor.GREEN));
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("reload").executes(ctx -> {
                        reloadAllConfigs();
                        ctx.getSource().getSender().sendMessage(Component.text(
                            "[MLAC] Config reloaded (autoban=" + (autoBanConfig.enabled ? autoBanConfig.resolvedMode() : "OFF")
                                + ", antiesp=" + antiEsp.enabled
                                + ", antiseedcracker=" + (antiSeedCrackerConfig != null && antiSeedCrackerConfig.enabled) + ").",
                            NamedTextColor.GREEN
                        ));
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(Commands.literal("profile")
                        .then(Commands.argument("target", StringArgumentType.word())
                            .suggests((c, b) -> {
                                for (Player online : Bukkit.getOnlinePlayers()) {
                                    b.suggest(online.getName());
                                }
                                return b.buildFuture();
                            })
                            .executes(ctx -> {
                                String raw = StringArgumentType.getString(ctx, "target");
                                UUID id = resolvePlayerId(raw);
                                if (id == null) {
                                    ctx.getSource().getSender().sendMessage(Component.text("[MLAC] Could not resolve player or UUID: " + raw, NamedTextColor.RED));
                                    return 0;
                                }
                                Player online = Bukkit.getPlayer(id);
                                PlayerTelemetryState st = engine.get(id);
                                long nowMs = System.currentTimeMillis();
                                String pingStr = "offline";
                                if (online != null) {
                                    int ka = ((CraftPlayer) online).getHandle().connection.latency();
                                    if (st != null && st.getRttTracker().hasSample()) {
                                        float eff = st.getEffectivePingMs(ka);
                                        pingStr = String.format(Locale.ROOT, "%.0fms (ka=%dms%s)", eff, ka, st.getRttTracker().isSpoofSuspected() ? ", spoof?" : "");
                                    } else {
                                        pingStr = ka + "ms";
                                    }
                                }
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
                                String evStr = autoBanEngine != null ? autoBanEngine.summarizePlayer(id, nowMs) : "off";
                                ctx.getSource().getSender().sendMessage(Component.text(
                                    "[MLAC] Profile " + raw + " (" + id + ") ping=" + pingStr + "\n  ML: " + mlStr + "\n  Evidence: " + evStr,
                                    NamedTextColor.AQUA
                                ));
                                return Command.SINGLE_SUCCESS;
                            })))
                    .then(Commands.literal("status").executes(ctx -> {
                        AsyncAntiCheatEngine.StatusSnapshot s = engine.status();
                        MinecraftServer srv = ((CraftServer) Bukkit.getServer()).getServer();
                        float mspt = srv.getCurrentSmoothedTickTime();
                        AutoBanEngine.StatusSnapshot ab = autoBanEngine.status(System.currentTimeMillis());
                        String msg = String.format(
                            Locale.ROOT,
                            "[MLAC] backend=%s players=%d inferences=%d batches=%d(avg=%.1f,fallbacks=%d) coalesced=%d dropped=%d alerts=%d recorded=%d avg=%.1fus waitMax=%.1fms queue=%d(peak=%d) mspt=%.2f espHidden=%d mode=%s autoban=%s(trig=%d,ban=%d,sup=%d,wave=%d,breaker=%s)",
                            s.backend(), s.trackedPlayers(), s.inferencesRun(), engine.batchesRun(), engine.avgBatchSize(), engine.batchFallbacks(), s.coalescedWindows(), s.droppedWindows(),
                            s.totalAlerts(), s.recordedWindows(), s.avgInferenceMicros(), s.maxWaitMicros() / 1000.0,
                            s.queueDepth(), s.peakQueueDepth(),
                            mspt, antiEsp.totalHiddenPairs(),
                            scoringConfig.isPunishEnabled() ? scoringConfig.punishmentAction : "ALERT-ONLY",
                            ab.enabled() ? ab.mode() : "OFF",
                            ab.totalBansTriggered(), ab.totalBansExecuted(), ab.totalSuppressedBySafety(),
                            ab.pendingWaveBans(), ab.circuitBreakerTripped() ? "TRIPPED" : "OK"
                        );
                        ctx.getSource().getSender().sendMessage(Component.text(msg, NamedTextColor.AQUA));
                        return Command.SINGLE_SUCCESS;
                    }))
                    .build(),
                "ML Anti-Cheat administration commands"
            );
        });

        getLogger().info("MLAntiCheat enabled (backend=" + model.backendName()
            + ", mode=" + (scoringConfig.isPunishEnabled() ? scoringConfig.punishmentAction : "ALERT-ONLY")
            + ", autoban=" + (autoBanConfig.enabled ? autoBanConfig.resolvedMode() : "OFF") + ")");
    }

    @Override
    public void onDisable() {
        try {
            ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
        } catch (Throwable ignored) {}
        removeStandingOnAirLogFilter();
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                Channel ch = ((CraftPlayer) p).getHandle().connection.connection.channel;
                if (ch.pipeline().get(HANDLER_NAME) != null) {
                    ch.pipeline().remove(HANDLER_NAME);
                }
            } catch (Throwable ignored) {}
        }
        // Reveal all Anti-ESP hidden players cleanly on disable
        if (antiEspController != null) {
            antiEspController.revealAllAndClear(antiEsp);
        }
        if (engine != null) {
            engine.close();
        }
    }

    private void attachPacketTap(Channel channel) {
        if (channel == null || channel.pipeline().get(HANDLER_NAME) != null) {
            return;
        }
        if (channel.pipeline().get("packet_handler") == null) {
            return;
        }
        channel.pipeline().addBefore("packet_handler", HANDLER_NAME, new ChannelDuplexHandler() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                long nowNs = System.nanoTime();
                try {
                    PacketListener listener = null;
                    if (ctx.pipeline().get("packet_handler") instanceof Connection conn) {
                        listener = conn.getPacketListener();
                    }
                    if (listener instanceof ServerGamePacketListenerImpl game) {
                        onRawPacket(game, msg, nowNs);
                    }
                } catch (Throwable t) {
                    logNettyFailure("read", t);
                }
                super.channelRead(ctx, msg);
            }

            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                try {
                    if (msg instanceof ClientboundLevelChunkWithLightPacket chunkPkt) {
                        PacketListener listener = null;
                        if (ctx.pipeline().get("packet_handler") instanceof Connection conn) {
                            listener = conn.getPacketListener();
                        }
                        if (listener instanceof ServerGamePacketListenerImpl game && game.player != null) {
                            ServerPlayer sp = game.player;
                            PlayerTelemetryState st = engine.get(sp.getUUID());
                            PlayerTelemetryState.NettySnapshot snap = st != null ? st.getNettySnapshot() : null;
                            if (snap != null) {
                                msg = ChunkBaitInjector.maybeInject(chunkPkt, snap, sp.getUUID(), st.getHoneypotTrap(), System.currentTimeMillis());
                            }
                        }
                    } else if (msg instanceof ClientboundSetEntityMotionPacket
                        || msg instanceof ClientboundAddEntityMotionPacket
                        || msg instanceof ClientboundExplodePacket) {
                        PacketListener listener = null;
                        if (ctx.pipeline().get("packet_handler") instanceof Connection conn) {
                            listener = conn.getPacketListener();
                        }
                        if (listener instanceof ServerGamePacketListenerImpl game && game.player != null) {
                            ServerPlayer sp = game.player;
                            PlayerTelemetryState st = engine.get(sp.getUUID());
                            PlayerTelemetryState.NettySnapshot snap = st != null ? st.getNettySnapshot() : null;
                            if (st != null && snap != null) {
                                long monoNowMs = PhysicsState.monotonicMs();
                                if (msg instanceof ClientboundAddEntityMotionPacket addMot && addMot.id() == snap.entityId()) {
                                    // MC 26.4.1 ServerExplosion impulse (Wind Burst, Wind Charge, TNT, Crystals, Anchors)
                                    Vec3 imp = addMot.impulse();
                                    st.getPhysics().recordExpectedVelocity(physicsConfig, imp.x, imp.y, imp.z, snap.pingMs());
                                    // Short liftoff suppression only; extends if the player actually becomes airborne (prevents grounded PvP bypass)
                                    st.onVelocityLaunch(36, 12, 140);
                                } else if (msg instanceof ClientboundSetEntityMotionPacket mot && mot.id() == snap.entityId()) {
                                    Vec3 m = mot.movement();
                                    if (st.getPhysics().consumeSkipExpectedVelocity(m.x, m.y, m.z, monoNowMs)) {
                                        super.write(ctx, msg, promise);
                                        return;
                                    }
                                    st.getPhysics().recordExpectedVelocity(physicsConfig, m.x, m.y, m.z, snap.pingMs());
                                    if (m.y >= 0.72 || m.lengthSqr() >= 1.5) {
                                        st.onVelocityLaunch(32, 20, 120);
                                    } else {
                                        // Normal/strong melee knockback: physics grace only (never lock ML or AutoBan grace in PvP)
                                        st.getPhysics().grantVelocityGrace(m.lengthSqr() >= 0.42 || m.y >= 0.42 ? 28 : 18);
                                    }
                                } else if (msg instanceof ClientboundExplodePacket exp) {
                                    Vec3 c = exp.center();
                                    double dx = snap.x() - c.x, dy = snap.y() - c.y, dz = snap.z() - c.z;
                                    double r = exp.radius() * 2.0 + 8.0;
                                    if (dx * dx + dy * dy + dz * dz <= r * r) {
                                        st.onVelocityLaunch(36, 12, 140);
                                    }
                                    // Clear & restore any bait veins inside or bordering the blast crater (TNT, beds, anchors, etc.)
                                    var restore = st.getHoneypotTrap().onExplosion(c.x, c.y, c.z, exp.radius());
                                    if (!restore.isEmpty()) {
                                        Bukkit.getScheduler().runTask(MlAntiCheatPaper.this, () -> {
                                            if (sp.hasDisconnected()) return;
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
                } catch (Throwable t) {
                    logNettyFailure("write", t);
                }
                super.write(ctx, msg, promise);
            }
        });
    }

    private void logNettyFailure(String dir, Throwable t) {
        long n = nettyTapFailures.incrementAndGet();
        if (n == 1L || (n % 1000L) == 0L) {
            getLogger().warning("[MLAC] Netty tap " + dir + " error (" + n + "x): " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private void refreshNettySnapshot(ServerPlayer sp, PlayerTelemetryState st, float pingMs, float mspt) {
        ServerLevel level = sp.level();
        boolean isNether = level.dimension() == net.minecraft.world.level.Level.NETHER;
        boolean isOverworld = level.dimension() == net.minecraft.world.level.Level.OVERWORLD;
        st.updateNettySnapshot(new PlayerTelemetryState.NettySnapshot(
            sp.getId(),
            sp.getX(), sp.getY(), sp.getZ(),
            sp.getYRot(),
            pingMs, mspt,
            isNether, isOverworld,
            level.getMinY(), level.getSectionsCount(),
            level.palettedContainerFactory()
        ));
    }

    private void onRawPacket(ServerGamePacketListenerImpl game, Object msg, long nowNs) {
        ServerPlayer sp = game.player;
        if (sp == null) return;
        PlayerTelemetryState st = engine.getOrCreate(sp.getUUID(), sp.getGameProfile().name());

        if (msg instanceof ServerboundPongPacket pong) {
            st.getRttTracker().onPong(pong.getId(), nowNs);
            return;
        }
        st.getRttTracker().onClientPacket(nowNs);

        if (msg instanceof ServerboundMovePlayerPacket mp) {
            st.onMovePacket(
                mp.getX(0.0), mp.getY(0.0), mp.getZ(0.0), mp.hasPosition(),
                mp.getYRot(0.0f), mp.getXRot(0.0f), mp.hasRotation(),
                mp.isOnGround(), mp.horizontalCollision(), nowNs
            );
        } else if (msg instanceof ServerboundSetCarriedItemPacket sci) {
            st.onSlotSwitch();
            int slot = sci.getSlot();
            PlayerTelemetryState.NettySnapshot snap = st.getNettySnapshot();
            float ping = snap != null ? snap.pingMs() : 0f;
            float mspt = snap != null ? snap.serverMspt() : 0f;
            long swapNowMs = PhysicsState.monotonicMs(nowNs);
            if (slot >= 0 && slot < 9) {
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    if (isLungeSpear(sp.getInventory().getItem(slot), sp.level())) {
                        st.markLungeSpearHeld(swapNowMs);
                    }
                });
            }
            String swapAlert = st.getAttributeSwapDetector().onSlotChange(slot, nowNs, ping, mspt);
            if (swapAlert != null) {
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    emitPhysicsAlert(sp.getGameProfile().name(), swapAlert, ping, mspt);
                    recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.ATTRIBUTE_SWAP, swapAlert, ping, mspt);
                });
            }
        } else if (msg instanceof ServerboundContainerClickPacket) {
            // Capture true Netty-thread receive time in FIFO order; pre-click item checks run in InventoryClickEvent
            st.recordContainerClickNettyMs(PhysicsState.monotonicMs(nowNs));
        } else if (msg instanceof ServerboundUseItemOnPacket) {
            st.onBlockPlace();
        } else if (msg instanceof ServerboundUseItemPacket useItem) {
            net.minecraft.world.InteractionHand hand = useItem.hand();
            Bukkit.getScheduler().runTask(this, () -> {
                if (sp.hasDisconnected()) return;
                if (sp.isFallFlying()) {
                    ItemStack stack = sp.getItemInHand(hand);
                    Fireworks fw = stack.get(DataComponents.FIREWORKS);
                    if (fw != null) {
                        st.onFireworkBoost(Math.max(60, (fw.flightDuration() + 1) * 20 + 25));
                    }
                }
            });
        } else if (msg instanceof ServerboundAttackPacket atk) {
            int entityId = atk.entityId();
            PlayerTelemetryState.NettySnapshot snap = st.getNettySnapshot();
            st.getAttributeSwapDetector().onAttack(nowNs, snap != null ? snap.pingMs() : 0f, snap != null ? snap.serverMspt() : 0f);
            // Fake honeypot bait entities do not exist in ServerLevel so PrePlayerAttackEntityEvent never fires for them.
            // Real-entity Reach/Hitbox checks run synchronously inside PrePlayerAttackEntityEvent (zero Netty->Bukkit race).
            if (st.getHoneypotEspTrap().matchesActive(entityId)) {
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    HoneypotEspTrap trap = st.getHoneypotEspTrap();
                    if (trap.matchesActive(entityId)) {
                        sp.connection.send(new ClientboundRemoveEntitiesPacket(entityId));
                        boolean occluded = isBaitOccluded(sp, sp.level(), trap);
                        String espHit = trap.onAttack(entityId, occluded);
                        if (espHit != null) {
                            float ping = st.getEffectivePingMs(sp.connection.latency());
                            float mspt = sp.level().getServer().getCurrentSmoothedTickTime();
                            emitPhysicsAlert(sp.getGameProfile().name(), espHit, ping, mspt);
                            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.HONEYPOT_ESP_ATTACK, espHit, ping, mspt);
                        }
                    }
                });
            }
        } else if (msg instanceof ServerboundPlayerActionPacket act) {
            ServerboundPlayerActionPacket.Action action = act.getAction();
            BlockPos pos = act.getPos();
            if (action == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    ServerLevel level = sp.level();
                    BlockState bs = level.getBlockState(pos);
                    float progress = bs.getDestroyProgress(sp, level, pos);
                    float expectedTicks = progress <= 0f ? 200f : (1.0f / progress);
                    st.onStartBreak(expectedTicks);
                    // Check Honeypot bait-ore trap FIRST (direct hit = X-Ray, adjacent = seamless stone restore)
                    long nowMs = PhysicsState.monotonicMs();
                    HoneypotOreTrap.MineReaction reaction = st.getHoneypotTrap().onStartBreak(pos.getX(), pos.getY(), pos.getZ());
                    for (int[] rp : reaction.positionsToRestore()) {
                        BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                        sp.connection.send(new ClientboundBlockUpdatePacket(restorePos, level.getBlockState(restorePos)));
                    }
                    if (reaction.alertDetail() != null) {
                        float ping = st.getEffectivePingMs(sp.connection.latency());
                        float mspt = level.getServer().getCurrentSmoothedTickTime();
                        emitPhysicsAlert(sp.getGameProfile().name(), reaction.alertDetail(), ping, mspt);
                        recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.HONEYPOT_ORE_HIT, reaction.alertDetail(), ping, mspt);
                        if (physicsConfig.cancelViolations) {
                            st.getPhysics().markCancelBreak(pos.getX(), pos.getY(), pos.getZ(), nowMs);
                        }
                    }

                    // Track player's actual mined ore preference so bait veins adapt naturally
                    String oreFamily = oreFamilyForBlock(bs);
                    if (oreFamily != null) {
                        st.getHoneypotTrap().recordMinedOre(oreFamily, nowMs);
                    }

                    // Record block class & exposure at START for X-Ray hidden-vein specialist
                    MiningBehaviorTracker.BlockClass bcls = classifyBlock(bs);
                    if (bcls != MiningBehaviorTracker.BlockClass.OTHER) {
                        boolean hidden = isBlockFullyHidden(level, pos);
                        String xrayAlert = st.getMiningTracker().onBlockMined(
                            bcls, pos.getX(), pos.getY(), pos.getZ(), hidden, System.currentTimeMillis()
                        );
                        if (xrayAlert != null) {
                            float ping = st.getEffectivePingMs(sp.connection.latency());
                            float mspt = level.getServer().getCurrentSmoothedTickTime();
                            emitPhysicsAlert(sp.getGameProfile().name(), xrayAlert, ping, mspt);
                            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.XRAY_HEURISTIC, xrayAlert, ping, mspt);
                        }
                    }
                });
            } else if (action == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
                // Dispatch on server thread so STOP stays strictly FIFO-ordered after START
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    if (st.onStopBreak()) {
                        float ping = st.getEffectivePingMs(sp.connection.latency());
                        float mspt = sp.level().getServer().getCurrentSmoothedTickTime();
                        long brkNowMs = PhysicsState.monotonicMs();
                        String brkAlert = st.getPhysics().checkFastBreak(
                            physicsConfig,
                            st.getLastBreakActualTicks(),
                            st.getLastBreakExpectedTicks(),
                            ping,
                            mspt,
                            brkNowMs
                        );
                        if (brkAlert != null) {
                            emitPhysicsAlert(sp.getGameProfile().name(), brkAlert, ping, mspt);
                            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, brkAlert, ping, mspt);
                        }
                        if (physicsConfig.cancelViolations && st.getPhysics().wasLastFastBreakViolated()) {
                            st.getPhysics().markCancelBreak(pos.getX(), pos.getY(), pos.getZ(), brkNowMs);
                            sp.connection.send(new ClientboundBlockUpdatePacket(pos, sp.level().getBlockState(pos)));
                        }
                    }
                });
            } else if (action == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK) {
                st.getPhysics().clearPendingCancelBreak();
                Bukkit.getScheduler().runTask(this, () -> {
                    if (!sp.hasDisconnected()) st.onAbortBreak();
                });
            } else if (action == ServerboundPlayerActionPacket.Action.STAB) {
                long stabNowMs = PhysicsState.monotonicMs(nowNs);
                Bukkit.getScheduler().runTask(this, () -> {
                    if (sp.hasDisconnected()) return;
                    st.onAttack(0f, 0f);
                    if (hasLungeSpear(sp) || st.recentlyHeldLungeSpear(stabNowMs, 400L)) {
                        st.markLungeSpearHeld(stabNowMs);
                        st.onVelocityLaunch(36, 16, 120);
                    }
                });
            }
        }
    }

    private void tickAllPlayers() {
        MinecraftServer srv = ((CraftServer) Bukkit.getServer()).getServer();
        float mspt = srv.getCurrentSmoothedTickTime();
        long tickNowMs = System.currentTimeMillis();
        if (autoBanEngine != null) {
            autoBanEngine.observeServerMspt(mspt, tickNowMs);
            autoBanEngine.pollDueWaveBans(tickNowMs);
            if (++evidenceEvictCounter >= 1200) {
                evidenceEvictCounter = 0;
                autoBanEngine.evictStaleEvidence(tickNowMs);
            }
        }
        int stride = scoringConfig.inferenceStride;

        for (Player p : Bukkit.getOnlinePlayers()) {
            ServerPlayer sp = ((CraftPlayer) p).getHandle();
            GameType gt = sp.gameMode.getGameModeForPlayer();
            if (gt == GameType.CREATIVE || gt == GameType.SPECTATOR) {
                continue;
            }
            PlayerTelemetryState st = engine.getOrCreate(sp.getUUID(), sp.getGameProfile().name());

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
            refreshNettySnapshot(sp, st, pingMs, mspt);
            long monoNowMs = PhysicsState.monotonicMs(tickNowNs);

            if (hasLungeSpear(sp)) {
                st.markLungeSpearHeld(monoNowMs);
            }

            if (inSpecialBlock || onBounceOrSticky) {
                st.getPhysics().grantGrace(18);
                if (autoBanEngine != null) autoBanEngine.grantPlayerGrace(sp.getUUID(), 1_500L, tickNowMs);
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
                physicsConfig,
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
                physicsConfig,
                sp.isFallFlying(), sp.isAutoSpinAttack(),
                serverGround, inLiquid, isVehicle, allowFlight, levitation, slowFalling,
                mspt, nowMs
            );
            if (elytraAlert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), elytraAlert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, elytraAlert, pingMs, mspt);
            }
            if (physicsConfig.cancelViolations && st.getPhysics().wasLastElytraViolated()) {
                sp.stopFallFlying();
            }

            // Deterministic NoSlow check (honors MC 26.4.1 DataComponents.USE_EFFECTS so spears/full-speed items never false-flag)
            ItemStack useItem = sp.getUseItem();
            boolean usingItem = sp.isUsingItem() && !useItem.isEmpty();
            UseEffects useEffects = usingItem ? useItem.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT) : UseEffects.DEFAULT;
            String noSlowAlert = st.getPhysics().checkNoSlow(
                physicsConfig,
                usingItem, sp.getTicksUsingItem(),
                serverGround, inLiquid, isGliding, isVehicle,
                speedAmp, pingMs, mspt, nowMs,
                useEffects.speedMultiplier(), useEffects.canSprint()
            );
            if (noSlowAlert != null) {
                emitPhysicsAlert(sp.getGameProfile().name(), noSlowAlert, pingMs, mspt);
                recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, noSlowAlert, pingMs, mspt);
            }
            if (physicsConfig.cancelViolations && physicsConfig.enableSetback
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
                    physicsConfig,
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
                if (physicsConfig.cancelViolations && st.getPhysics().wasLastVelocityViolated()) {
                    double rvx = st.getPhysics().getLastVelReapplyX();
                    double rvy = st.getPhysics().getLastVelReapplyY();
                    double rvz = st.getPhysics().getLastVelReapplyZ();
                    st.getPhysics().markSkipExpectedVelocity(rvx, rvy, rvz, nowMs);
                    sp.setDeltaMovement(rvx, rvy, rvz);
                    sp.connection.send(new ClientboundSetEntityMotionPacket(sp.getId(), new Vec3(rvx, rvy, rvz)));
                    if (physicsConfig.enableSetback && !ceilingBlocked && !wallBlocked) {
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
                engine.submitWindow(st, st.copyWindow(), pingMs, mspt);
            } else if (st.shouldRecordSuppressedWindow(stride)) {
                engine.submitRecordOnly(st, st.copyWindow(), pingMs, mspt);
            }
        }

        // Distance-gated Anti-ESP (hides distant players behind solid walls; Tab List stays intact)
        if (antiEsp.enabled && ++antiEspTickCounter >= Math.max(1, antiEsp.checkIntervalTicks)) {
            antiEspTickCounter = 0;
            antiEspController.update(antiEsp);
        }
    }

    private void tickHoneypotEsp(ServerPlayer sp, ServerLevel level, HoneypotEspTrap trap, long nowMs, float pingMs, float mspt, boolean skipBait) {
        int expiredId = trap.pollExpired(nowMs);
        if (expiredId >= 0) {
            sp.connection.send(new ClientboundRemoveEntitiesPacket(expiredId));
        }
        if (trap.isActive()) {
            // Immediately despawn if player moved close, launched, or gained line of sight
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
        if (skipBait || !antiEsp.enabled || !trap.canSpawn(nowMs)) return;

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
                org.bukkit.Bukkit.getLogger().warning("[MLAC] Bait head-rotation packet encode failed (" + n + "x): " + t.getClass().getSimpleName() + ": " + t.getMessage());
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

    private static boolean isBaitOccluded(ServerPlayer sp, ServerLevel level, HoneypotEspTrap trap) {
        return isBaitOccluded(sp, level, trap.getX(), trap.getY(), trap.getZ());
    }

    private static boolean isBaitOccluded(ServerPlayer sp, ServerLevel level, double tx, double ty, double tz) {
        Vec3 vEye = sp.getEyePosition();
        Vec3 tEye = new Vec3(tx, ty + 1.6, tz);
        Vec3 tFeet = new Vec3(tx, ty + 0.3, tz);
        return level.clip(new ClipContext(vEye, tEye, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, sp)).getType() == HitResult.Type.BLOCK
            && level.clip(new ClipContext(vEye, tFeet, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, sp)).getType() == HitResult.Type.BLOCK;
    }

    private static float allowedBaseReach(ServerPlayer sp) {
        double reach = Math.max(3.0, sp.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE));
        AttackRange ar = sp.getMainHandItem().get(DataComponents.ATTACK_RANGE);
        if (ar != null) {
            reach = Math.max(reach, ar.effectiveMaxRange(sp) + ar.hitboxMargin());
        }
        return (float) reach;
    }

    private static float extraHitboxMargin(ServerPlayer sp) {
        AttackRange ar = sp.getMainHandItem().get(DataComponents.ATTACK_RANGE);
        return ar != null ? Math.max(0f, ar.hitboxMargin()) : 0f;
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

    private static MiningBehaviorTracker.BlockClass classifyBlock(BlockState bs) {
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

    private static boolean isBlockFullyHidden(ServerLevel level, BlockPos pos) {
        for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
            BlockState adj = level.getBlockState(pos.relative(dir));
            if (adj.isAir() || !adj.canOcclude()) {
                return false;
            }
        }
        return true;
    }

    private static String oreFamilyForBlock(BlockState bs) {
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

    private int setRecording(org.bukkit.command.CommandSender sender, Player target, String mode) {
        PlayerTelemetryState st = engine.getOrCreate(target.getUniqueId(), target.getName());
        if (mode.equals("stop") || mode.equals("off")) {
            st.setRecordLabel(null);
            engine.flushRecordWriters();
            sender.sendMessage(Component.text("[MLAC] Stopped recording " + target.getName() + ".", NamedTextColor.YELLOW));
        } else if (mode.equals("legit") || mode.equals("cheat")) {
            st.setRecordLabel(mode);
            sender.sendMessage(Component.text("[MLAC] Recording " + target.getName() + " as '" + mode + "'.", NamedTextColor.GREEN));
        } else {
            sender.sendMessage(Component.text("[MLAC] Usage: /mlac record [player] <legit|cheat|stop>", NamedTextColor.RED));
            return 0;
        }
        return Command.SINGLE_SUCCESS;
    }

    private void emitPhysicsAlert(String playerName, String detail, float pingMs, float mspt) {
        String text = String.format(
            Locale.ROOT,
            "[MLAC] %s flagged [PHYSICS:%s] ping=%.0fms mspt=%.1fms",
            playerName, detail, pingMs, mspt
        );
        getLogger().warning(text);
        Component comp = Component.text(text, NamedTextColor.GOLD);
        for (UUID id : alertSubscribers) {
            Player staff = Bukkit.getPlayer(id);
            if (staff != null && staff.hasPermission("mlac.admin")) {
                staff.sendMessage(comp);
            }
        }
    }

    private void handleAlert(AlertEvent ev) {
        String text = String.format(
            Locale.ROOT,
            "[MLAC] %s flagged [%s] p=%.2f agg=%.2f buf=%.1f ping=%.0fms mspt=%.1fms",
            ev.playerName(), ev.category(), ev.windowProb(), ev.aggScore(), ev.buffer(), ev.pingMs(), ev.serverMspt()
        );
        getLogger().warning(text);
        Component comp = Component.text(text, NamedTextColor.RED);
        Bukkit.getScheduler().runTask(this, () -> {
            for (UUID id : alertSubscribers) {
                Player staff = Bukkit.getPlayer(id);
                if (staff != null && staff.hasPermission("mlac.admin")) {
                    staff.sendMessage(comp);
                }
            }
        });
    }

    private void recordBanSignal(UUID playerId, String playerName, AutoBanEngine.SignalType type, String detail, float pingMs, float mspt) {
        if (autoBanEngine == null) return;
        int online = Bukkit.getOnlinePlayers().size();
        autoBanEngine.recordSignal(playerId, playerName, type, detail, pingMs, mspt, online, System.currentTimeMillis());
    }

    private void executePermanentBan(AutoBanEngine.BanDecision dec) {
        Bukkit.getScheduler().runTask(this, () -> {
            MinecraftServer srv = ((CraftServer) Bukkit.getServer()).getServer();
            String reason = autoBanConfig.banMessage;
            NameAndId entry = new NameAndId(dec.playerId(), dec.playerName());
            srv.getPlayerList().getBans().add(new UserBanListEntry(entry, null, "MLAntiCheat", null, reason));
            getLogger().warning(
                "[MLAC] [PERMA-BAN] Permanently banned " + dec.playerName()
                    + " (" + dec.playerId() + ") [" + dec.tier() + "]: " + dec.reason()
            );
            Player target = Bukkit.getPlayer(dec.playerId());
            if (target != null && target.isOnline()) {
                target.kick(Component.text(reason, NamedTextColor.RED));
            }
        });
    }

    private void handlePunish(AlertEvent ev) {
        if (!scoringConfig.isPunishEnabled()) return;
        if (scoringConfig.punishmentAction.equalsIgnoreCase("KICK")) {
            Bukkit.getScheduler().runTask(this, () -> {
                Player target = Bukkit.getPlayer(ev.playerId());
                if (target != null && target.isOnline()) {
                    target.kick(Component.text("Disconnected by anti-cheat (anomalous behavior detected).", NamedTextColor.RED));
                }
            });
            return;
        }
        String detail = String.format(Locale.ROOT, "ML[%s] p=%.2f agg=%.2f buf=%.1f", ev.category(), ev.windowProb(), ev.aggScore(), ev.buffer());
        recordBanSignal(ev.playerId(), ev.playerName(), AutoBanEngine.SignalType.ML, detail, ev.pingMs(), ev.serverMspt());
    }

    private UUID resolvePlayerId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {}
        Player online = Bukkit.getPlayerExact(raw);
        if (online != null) return online.getUniqueId();
        org.bukkit.OfflinePlayer offline = Bukkit.getOfflinePlayerIfCached(raw);
        return offline != null ? offline.getUniqueId() : null;
    }

    private boolean clearAllPlayerData(UUID id) {
        boolean cleared = autoBanEngine != null && autoBanEngine.clearPlayer(id);
        if (antiEsp != null) antiEsp.removePlayer(id);
        if (engine != null) engine.remove(id);
        return cleared;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        UUID id = p.getUniqueId();
        ServerPlayer sp = ((CraftPlayer) p).getHandle();
        attachPacketTap(sp.connection.connection.channel);
        // Retain non-stale AutoBan evidence across relogs (wipes only on unban/pardon/clear/decay)
        if (autoBanEngine != null) autoBanEngine.onPlayerJoin(id, p.getName());
        if (antiEsp != null) antiEsp.removePlayer(id);
        engine.remove(id);
        PlayerTelemetryState st = engine.getOrCreate(id, p.getName());
        st.onTeleportOrReset(sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot(), 40);
        refreshNettySnapshot(sp, st, sp.connection.latency(), ((CraftServer) Bukkit.getServer()).getServer().getCurrentSmoothedTickTime());
        if (autoBanEngine != null) autoBanEngine.grantPlayerGrace(id, 4_000L, System.currentTimeMillis());
        if (p.hasPermission("mlac.admin")) {
            alertSubscribers.add(id);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        alertSubscribers.remove(id);
        if (antiEsp != null) antiEsp.removePlayer(id);
        if (autoBanEngine != null) autoBanEngine.removePlayer(id);
        engine.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        ServerPlayer sp = ((CraftPlayer) event.getPlayer()).getHandle();
        PlayerTelemetryState st = engine.get(sp.getUUID());
        if (st != null && event.getTo() != null) {
            st.onTeleportOrReset(
                event.getTo().getX(), event.getTo().getY(), event.getTo().getZ(),
                event.getTo().getYaw(), event.getTo().getPitch(), 20
            );
            refreshNettySnapshot(sp, st, sp.connection.latency(), ((CraftServer) Bukkit.getServer()).getServer().getCurrentSmoothedTickTime());
        }
        if (autoBanEngine != null) autoBanEngine.grantPlayerGrace(sp.getUUID(), 2_000L, System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        ServerPlayer sp = ((CraftPlayer) event.getPlayer()).getHandle();
        PlayerTelemetryState st = engine.get(sp.getUUID());
        if (st != null) {
            st.onTeleportOrReset(
                event.getRespawnLocation().getX(), event.getRespawnLocation().getY(), event.getRespawnLocation().getZ(),
                event.getRespawnLocation().getYaw(), event.getRespawnLocation().getPitch(), 40
            );
            refreshNettySnapshot(sp, st, sp.connection.latency(), ((CraftServer) Bukkit.getServer()).getServer().getCurrentSmoothedTickTime());
        }
        if (autoBanEngine != null) autoBanEngine.grantPlayerGrace(sp.getUUID(), 4_000L, System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        PlayerTelemetryState st = engine.get(event.getPlayer().getUniqueId());
        if (st != null) {
            st.grantGraceTicks(30);
            st.getScorer().reset();
        }
        if (autoBanEngine != null) autoBanEngine.grantPlayerGrace(event.getPlayer().getUniqueId(), 3_000L, System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPreAttack(PrePlayerAttackEntityEvent event) {
        ServerPlayer sp = ((CraftPlayer) event.getPlayer()).getHandle();
        PlayerTelemetryState st = engine.getOrCreate(sp.getUUID(), sp.getGameProfile().name());
        Entity target = sp.level().getEntity(event.getAttacked().getEntityId());
        if (target == null) {
            st.onAttack(0f, 0f);
            return;
        }
        Vec3 eye = sp.getEyePosition();
        AABB box = target.getBoundingBox();
        Vec3 center = box.getCenter();
        float dist = TargetMath.distance(eye.x, eye.y, eye.z, center.x, center.y, center.z);
        float ang = TargetMath.angleDeltaDegrees(eye.x, eye.y, eye.z, sp.getYRot(), sp.getXRot(), center.x, center.y, center.z);
        st.onAttack(dist, ang);
        if (!physicsConfig.enabled) return;

        float boxDist = TargetMath.distanceToBox(eye.x, eye.y, eye.z, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
        float ping = st.getEffectivePingMs(sp.connection.latency());
        float mspt = sp.level().getServer().getCurrentSmoothedTickTime();
        long atkNowMs = PhysicsState.monotonicMs();
        float allowedReach = allowedBaseReach(sp);
        String reachAlert = st.getPhysics().checkReach(physicsConfig, boxDist, ping, mspt, atkNowMs, allowedReach);
        if (reachAlert != null) {
            emitPhysicsAlert(sp.getGameProfile().name(), reachAlert, ping, mspt);
            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, reachAlert, ping, mspt);
        }
        double rayLen = Math.max(boxDist + 2.0, allowedReach + 1.0);
        float missCur = TargetMath.rayDistanceToBox(eye.x, eye.y, eye.z, sp.getYRot(), sp.getXRot(), rayLen, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
        float missPrev = TargetMath.rayDistanceToBox(eye.x, eye.y, eye.z, st.getLastYaw(), st.getLastPitch(), rayLen, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
        float rayMiss = Math.min(missCur, missPrev);
        String hbAlert = st.getPhysics().checkHitbox(physicsConfig, rayMiss, dist, extraHitboxMargin(sp), st.getLastAngVel(), ping, mspt, atkNowMs);
        if (hbAlert != null) {
            emitPhysicsAlert(sp.getGameProfile().name(), hbAlert, ping, mspt);
            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.PHYSICS, hbAlert, ping, mspt);
        }
        if (physicsConfig.cancelViolations
            && (st.getPhysics().wasLastReachViolated() || st.getPhysics().wasLastHitboxViolated())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player breaker = event.getPlayer();
        Block b = event.getBlock();
        PlayerTelemetryState st = engine.get(breaker.getUniqueId());
        if (physicsConfig.enabled && physicsConfig.cancelViolations && st != null) {
            if (st.getPhysics().consumeCancelBreak(b.getX(), b.getY(), b.getZ(), PhysicsState.monotonicMs())) {
                event.setCancelled(true);
                return;
            }
        }
        // Restore any OTHER player's fake ore vein exposed by this block break
        ServerLevel level = ((CraftWorld) b.getWorld()).getHandle();
        restoreNeighborBaitsForAll(level, breaker.getUniqueId(), b.getX(), b.getY(), b.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!event.getBlockPlaced().getType().isSolid()) return;
        ServerPlayer sp = ((CraftPlayer) event.getPlayer()).getHandle();
        PlayerTelemetryState st = engine.get(sp.getUUID());
        if (st == null) return;
        Block b = event.getBlockPlaced();
        float ping = st.getEffectivePingMs(sp.connection.latency());
        float mspt = sp.level().getServer().getCurrentSmoothedTickTime();
        String scafAlert = st.getScaffoldDetector().onBlockPlace(
            b.getX(), b.getY(), b.getZ(),
            sp.getX(), sp.getY(), sp.getZ(),
            sp.getXRot(), sp.isShiftKeyDown(),
            sp.isInWater() || sp.isInLava(),
            sp.isFallFlying() || sp.isAutoSpinAttack(),
            sp.isPassenger(),
            ping, mspt, PhysicsState.monotonicMs()
        );
        if (scafAlert != null) {
            emitPhysicsAlert(sp.getGameProfile().name(), scafAlert, ping, mspt);
            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.SCAFFOLD, scafAlert, ping, mspt);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        ServerLevel level = ((CraftWorld) event.getBlock().getWorld()).getHandle();
        for (Block b : event.getBlocks()) {
            restoreNeighborBaitsForAll(level, null, b.getX(), b.getY(), b.getZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        ServerLevel level = ((CraftWorld) event.getBlock().getWorld()).getHandle();
        for (Block b : event.getBlocks()) {
            restoreNeighborBaitsForAll(level, null, b.getX(), b.getY(), b.getZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (!event.getBlock().getType().isSolid() || event.getTo().isSolid()) return;
        ServerLevel level = ((CraftWorld) event.getBlock().getWorld()).getHandle();
        Block b = event.getBlock();
        restoreNeighborBaitsForAll(level, null, b.getX(), b.getY(), b.getZ());
    }

    private void restoreNeighborBaitsForAll(ServerLevel level, UUID excludeId, int bx, int by, int bz) {
        for (ServerPlayer other : level.players()) {
            if (excludeId != null && other.getUUID().equals(excludeId)) continue;
            PlayerTelemetryState ost = engine.get(other.getUUID());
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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityResurrect(EntityResurrectEvent event) {
        if (event.getEntity() instanceof Player p) {
            PlayerTelemetryState st = engine.get(p.getUniqueId());
            if (st != null) {
                st.getInventoryMacroDetector().onTotemPop(PhysicsState.monotonicMs());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player p)) return;
        PlayerTelemetryState st = engine.get(p.getUniqueId());
        if (st == null) return;
        ServerPlayer sp = ((CraftPlayer) p).getHandle();
        int cid = sp.containerMenu.containerId;
        int rawSlot = event.getRawSlot();
        ClickType click = event.getClick();
        InventoryAction action = event.getAction();
        boolean quickOrSwap = action == InventoryAction.MOVE_TO_OTHER_INVENTORY
            || click == ClickType.SWAP_OFFHAND
            || click == ClickType.NUMBER_KEY;
        int btn = click == ClickType.SWAP_OFFHAND ? 40 : Math.max(0, event.getHotbarButton());
        double hs = Math.hypot(sp.getDeltaMovement().x, sp.getDeltaMovement().z);
        BlockState below = sp.getBlockStateOn();
        boolean onIce = below.is(Blocks.ICE) || below.is(Blocks.PACKED_ICE) || below.is(Blocks.BLUE_ICE) || below.is(Blocks.FROSTED_ICE);
        boolean movingFast = !sp.isInWater() && !sp.isInLava() && !sp.isFallFlying() && !sp.isPassenger()
            && sp.hurtTime == 0 && sp.onGround() && !onIce && (sp.isSprinting() || hs >= 0.14);
        // Exact pre-click totem verification (never fooled by a totem already sitting in offhand)
        org.bukkit.inventory.ItemStack cur = event.getCurrentItem();
        org.bukkit.inventory.ItemStack cursor = event.getCursor();
        org.bukkit.inventory.ItemStack hotbar = (click == ClickType.NUMBER_KEY && event.getHotbarButton() >= 0)
            ? p.getInventory().getItem(event.getHotbarButton())
            : null;
        boolean isTotemItem = (cur != null && cur.getType() == org.bukkit.Material.TOTEM_OF_UNDYING)
            || (cursor != null && cursor.getType() == org.bukkit.Material.TOTEM_OF_UNDYING)
            || (hotbar != null && hotbar.getType() == org.bukkit.Material.TOTEM_OF_UNDYING);
        long clickMs = st.consumeContainerClickNettyMs(PhysicsState.monotonicMs());
        float ping = st.getEffectivePingMs(sp.connection.latency());
        float mspt = sp.level().getServer().getCurrentSmoothedTickTime();
        String invAlert = st.getInventoryMacroDetector().onContainerClick(
            cid, rawSlot, btn, quickOrSwap, movingFast, isTotemItem, ping, mspt, clickMs
        );
        if (invAlert != null) {
            emitPhysicsAlert(sp.getGameProfile().name(), invAlert, ping, mspt);
            recordBanSignal(sp.getUUID(), sp.getGameProfile().name(), AutoBanEngine.SignalType.INVENTORY_MACRO, invAlert, ping, mspt);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        handleWorldExplosion(event.getLocation(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        handleWorldExplosion(event.getBlock().getLocation().add(0.5, 0.5, 0.5), event.blockList());
    }

    private void handleWorldExplosion(Location loc, java.util.List<Block> blocks) {
        if (loc == null || loc.getWorld() == null) return;
        ServerLevel level = ((CraftWorld) loc.getWorld()).getHandle();
        double cx = loc.getX(), cy = loc.getY(), cz = loc.getZ();
        double maxDistSq = 16.0; // min radius 4.0
        for (Block b : blocks) {
            double dx = b.getX() + 0.5 - cx;
            double dy = b.getY() + 0.5 - cy;
            double dz = b.getZ() + 0.5 - cz;
            double dSq = dx * dx + dy * dy + dz * dz;
            if (dSq > maxDistSq) maxDistSq = dSq;
        }
        float radius = (float) Math.sqrt(maxDistSq);

        // Immediately mark matching bait veins cleared for ALL players in this world (even >64b away!)
        java.util.List<java.util.AbstractMap.SimpleEntry<ServerPlayer, java.util.List<int[]>>> pending = null;
        for (ServerPlayer sp : level.players()) {
            PlayerTelemetryState st = engine.get(sp.getUUID());
            if (st == null) continue;
            java.util.List<int[]> restore = st.getHoneypotTrap().onExplosion(cx, cy, cz, radius);
            if (!restore.isEmpty()) {
                if (pending == null) pending = new java.util.ArrayList<>(4);
                pending.add(new java.util.AbstractMap.SimpleEntry<>(sp, restore));
            }
        }
        if (pending == null) return;
        final var toRestore = pending;
        // Send real post-blast block states on the next tick so clients see exact air/stone/netherrack
        Bukkit.getScheduler().runTask(this, () -> {
            for (var entry : toRestore) {
                ServerPlayer sp = entry.getKey();
                if (sp.hasDisconnected()) continue;
                ServerLevel lvl = sp.level();
                for (int[] rp : entry.getValue()) {
                    BlockPos restorePos = new BlockPos(rp[0], rp[1], rp[2]);
                    sp.connection.send(new ClientboundBlockUpdatePacket(restorePos, lvl.getBlockState(restorePos)));
                }
            }
        });
    }

    private void installStandingOnAirLogFilter() {
        if (this.standingOnAirLogFilter != null) return;
        try {
            var ctx = (org.apache.logging.log4j.core.LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
            var rootCfg = ctx.getConfiguration().getRootLogger();
            this.standingOnAirLogFilter = new org.apache.logging.log4j.core.filter.AbstractFilter() {
                @Override
                public Result filter(org.apache.logging.log4j.core.LogEvent event) {
                    var msg = event != null ? event.getMessage() : null;
                    if (msg != null) {
                        String text = msg.getFormattedMessage();
                        if (text != null && text.contains("standing on air - force-sending blocks below")) {
                            return Result.DENY;
                        }
                    }
                    return Result.NEUTRAL;
                }
            };
            rootCfg.addFilter(this.standingOnAirLogFilter);
            ctx.updateLoggers();
        } catch (Throwable t) {
            getLogger().fine("[MLAC] Optional log filter unavailable: " + t.getMessage());
        }
    }

    private void removeStandingOnAirLogFilter() {
        if (this.standingOnAirLogFilter == null) return;
        try {
            var ctx = (org.apache.logging.log4j.core.LoggerContext) org.apache.logging.log4j.LogManager.getContext(false);
            ctx.getConfiguration().getRootLogger().removeFilter(this.standingOnAirLogFilter);
            ctx.updateLoggers();
        } catch (Throwable t) {
            getLogger().fine("[MLAC] Could not remove optional log filter: " + t.getMessage());
        }
        this.standingOnAirLogFilter = null;
    }

    private void reloadAllConfigs() {
        reloadConfig();
        this.scoringConfig = PaperConfigLoader.loadScoring(getConfig());
        this.physicsConfig = PaperConfigLoader.loadPhysics(getConfig());
        this.autoBanConfig = PaperConfigLoader.loadAutoBan(getConfig());
        AntiEspState reloadedEsp = PaperConfigLoader.loadAntiEsp(getConfig());
        if (this.antiEsp != null) {
            boolean wasEnabled = this.antiEsp.enabled;
            if (wasEnabled && !reloadedEsp.enabled && this.antiEspController != null) {
                this.antiEspController.revealAllAndClear(this.antiEsp);
            }
            this.antiEsp.enabled = reloadedEsp.enabled;
            this.antiEsp.minDistance = reloadedEsp.minDistance;
            this.antiEsp.maxCheckDistance = reloadedEsp.maxCheckDistance;
            this.antiEsp.checkIntervalTicks = reloadedEsp.checkIntervalTicks;
            this.antiEsp.hideConfirmStreak = reloadedEsp.hideConfirmStreak;
            this.antiEsp.maxRaycastsPerUpdate = reloadedEsp.maxRaycastsPerUpdate;
        } else {
            this.antiEsp = reloadedEsp;
        }
        if (this.engine != null) this.engine.setConfig(this.scoringConfig);
        if (this.autoBanEngine != null) this.autoBanEngine.setConfig(this.autoBanConfig);
        this.antiSeedCrackerConfig = PaperConfigLoader.loadAntiSeedCracker(getConfig());
        applyAntiSeedCracker(false);
    }

    private void applyAntiSeedCracker(boolean startup) {
        AntiSeedCrackerConfig cfg = this.antiSeedCrackerConfig;
        if (cfg == null || !cfg.enabled) {
            return;
        }
        java.nio.file.Path paperWorldDefaults = java.nio.file.Path.of("config", "paper-world-defaults.yml");
        int warnNum = startup ? AntiSeedCrackerConfig.consumeStartupWarning(getDataFolder().toPath()) : 0;
        PaperSeedConfigPatcher.PatchResult result = null;
        String patchError = null;
        try {
            java.util.List<String> featureIds = java.util.List.of();
            if (cfg.randomizeFeatureSeeds) {
                featureIds = MinecraftServer.getServer()
                    .registryAccess()
                    .lookupOrThrow(Registries.FEATURE)
                    .listElements()
                    .map(h -> h.key().identifier().toString())
                    .sorted()
                    .toList();
            }
            result = PaperSeedConfigPatcher.patchFile(paperWorldDefaults, cfg, featureIds);
        } catch (java.io.IOException e) {
            patchError = e.getMessage();
        }
        boolean modified = result != null && result.modified();
        if (warnNum <= 0 && !modified && patchError == null) {
            return;
        }

        getLogger().warning("================================================================");
        if (warnNum > 0) {
            getLogger().warning("[MLAC] WARNING (" + warnNum + "/" + AntiSeedCrackerConfig.MAX_STARTUP_WARNINGS
                + "): Anti-SeedCracker is ENABLED (Paper config mode).");
            getLogger().warning("[MLAC] It ONLY protects newly generated chunks and breaks vanilla");
            getLogger().warning("[MLAC] seed parity (e.g. Chunkbase). Do NOT toggle casually on an");
            getLogger().warning("[MLAC] existing world or you may see chunk/structure mismatches.");
            if (warnNum == AntiSeedCrackerConfig.MAX_STARTUP_WARNINGS) {
                getLogger().warning("[MLAC] Future startup warnings will now be silenced (limit reached).");
            }
        }
        if (patchError != null) {
            getLogger().warning("[MLAC] Failed to patch " + paperWorldDefaults + ": " + patchError);
        } else if (modified) {
            if (result.backupCreated()) {
                getLogger().warning("[MLAC] Backed up " + result.targetFile() + " -> " + result.backupFile());
            }
            getLogger().warning("[MLAC] Updated " + result.targetFile() + ": " + String.join(", ", result.changes()));
            getLogger().warning("[MLAC] RESTART REQUIRED: Restart the server once so Paper generates");
            getLogger().warning("[MLAC] and applies the randomized feature/structure/slime seeds.");
        } else if (warnNum > 0) {
            getLogger().warning("[MLAC] Verified " + paperWorldDefaults + " already has Anti-SeedCracker seeds configured.");
        }
        getLogger().warning("================================================================");
    }
}
