package com.mlac.fabric;

import com.mlac.core.AntiEspState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Spatial-grid, budget-capped distance-gated Anti-ESP controller for Fabric.
 */
final class FabricAntiEspController {
    private static final double CELL_SIZE = 32.0;

    private int viewerCursor = 0;
    private final Map<ServerLevel, Map<Long, List<ServerPlayer>>> grids = new HashMap<>();

    void update(MinecraftServer server, AntiEspState antiEsp) {
        if (antiEsp == null || !antiEsp.enabled) return;
        var players = server.getPlayerList().getPlayers();
        int n = players.size();
        if (n < 2) return;

        double maxDist = antiEsp.maxCheckDistance;
        double maxSq = maxDist * maxDist;
        double minSq = antiEsp.minDistance * antiEsp.minDistance;
        int cellRadius = (int) Math.ceil(maxDist / CELL_SIZE);

        for (var worldMap : grids.values()) {
            for (var bucket : worldMap.values()) bucket.clear();
        }
        for (int i = 0; i < n; i++) {
            ServerPlayer sp = players.get(i);
            long key = AntiEspState.cellKey(sp.getX(), sp.getZ(), CELL_SIZE);
            grids.computeIfAbsent(sp.level(), k -> new HashMap<>())
                .computeIfAbsent(key, k -> new ArrayList<>(4))
                .add(sp);
        }

        int rayBudget = Math.max(8, antiEsp.maxRaycastsPerUpdate);
        int start = viewerCursor % n;
        for (int idx = 0; idx < n && rayBudget > 0; idx++) {
            int vi = (start + idx) % n;
            ServerPlayer viewer = players.get(vi);
            GameType vgt = viewer.gameMode.getGameModeForPlayer();
            boolean viewerExempt = (vgt == GameType.CREATIVE || vgt == GameType.SPECTATOR);
            Vec3 vEye = viewer.getEyePosition();
            ServerLevel vLevel = viewer.level();
            var worldGrid = grids.get(vLevel);
            if (worldGrid == null) continue;

            int vcx = (int) Math.floor(viewer.getX() / CELL_SIZE);
            int vcz = (int) Math.floor(viewer.getZ() / CELL_SIZE);

            boolean completedViewer = true;
            for (int dx = -cellRadius; dx <= cellRadius && rayBudget > 0; dx++) {
                for (int dz = -cellRadius; dz <= cellRadius && rayBudget > 0; dz++) {
                    long ckey = (((long) (vcx + dx)) << 32) | ((vcz + dz) & 0xFFFFFFFFL);
                    var bucket = worldGrid.get(ckey);
                    if (bucket == null) continue;
                    for (ServerPlayer target : bucket) {
                        if (rayBudget <= 0) {
                            completedViewer = false;
                            break;
                        }
                        if (viewer == target) continue;
                        double distSq = viewer.distanceToSqr(target);
                        boolean occluded = false;
                        if (!viewerExempt && distSq > minSq && distSq <= maxSq) {
                            rayBudget--;
                            Vec3 tEye = target.getEyePosition();
                            Vec3 tFeet = new Vec3(target.getX(), target.getY() + 0.3, target.getZ());
                            boolean eyeBlocked = vLevel.clip(new ClipContext(vEye, tEye, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer)).getType() == HitResult.Type.BLOCK;
                            boolean feetBlocked = eyeBlocked && vLevel.clip(new ClipContext(vEye, tFeet, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer)).getType() == HitResult.Type.BLOCK;
                            occluded = eyeBlocked && feetBlocked;
                        }
                        AntiEspState.Transition tr = antiEsp.update(viewer.getUUID(), target.getUUID(), distSq, occluded);
                        if (tr != AntiEspState.Transition.NO_CHANGE) {
                            Object te = ((com.mlac.fabric.mixin.ChunkMapAccessor) vLevel.getChunkSource().chunkMap)
                                .mlac$getEntityMap().get(target.getId());
                            if (te instanceof TrackedEntityAccess access) {
                                access.mlac$updatePlayer(viewer);
                            }
                        }
                    }
                }
            }
            viewerCursor = completedViewer ? ((vi + 1) % n) : vi;
        }
    }

    void revealAllAndClear(MinecraftServer server, AntiEspState antiEsp) {
        if (antiEsp == null) return;
        if (server != null) {
            var players = server.getPlayerList().getPlayers();
            for (ServerPlayer viewer : players) {
                for (ServerPlayer target : players) {
                    if (viewer == target) continue;
                    if (antiEsp.isHidden(viewer.getUUID(), target.getUUID())) {
                        antiEsp.update(viewer.getUUID(), target.getUUID(), 0.0, false);
                        Object te = ((com.mlac.fabric.mixin.ChunkMapAccessor) viewer.level().getChunkSource().chunkMap)
                            .mlac$getEntityMap().get(target.getId());
                        if (te instanceof TrackedEntityAccess access) {
                            access.mlac$updatePlayer(viewer);
                        }
                    }
                }
            }
        }
        antiEsp.clear();
        grids.clear();
    }

    void clear() {
        grids.clear();
    }
}
