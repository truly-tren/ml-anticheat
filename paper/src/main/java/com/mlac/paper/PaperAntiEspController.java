package com.mlac.paper;

import com.mlac.core.AntiEspState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Spatial-grid, budget-capped distance-gated Anti-ESP controller for PaperMC.
 */
final class PaperAntiEspController {
    private static final double CELL_SIZE = 32.0;

    private final Plugin plugin;
    private int viewerCursor = 0;
    private final Map<ServerLevel, Map<Long, List<Player>>> grids = new HashMap<>();
    private final List<Player> onlineScratch = new ArrayList<>();

    PaperAntiEspController(Plugin plugin) {
        this.plugin = plugin;
    }

    void update(AntiEspState antiEsp) {
        if (antiEsp == null || !antiEsp.enabled) return;
        onlineScratch.clear();
        onlineScratch.addAll(Bukkit.getOnlinePlayers());
        int n = onlineScratch.size();
        if (n < 2) return;

        double maxDist = antiEsp.maxCheckDistance;
        double maxSq = maxDist * maxDist;
        double minSq = antiEsp.minDistance * antiEsp.minDistance;
        int cellRadius = (int) Math.ceil(maxDist / CELL_SIZE);

        for (var worldMap : grids.values()) {
            for (var bucket : worldMap.values()) bucket.clear();
        }
        for (int i = 0; i < n; i++) {
            Player p = onlineScratch.get(i);
            ServerPlayer sp = ((CraftPlayer) p).getHandle();
            long key = AntiEspState.cellKey(sp.getX(), sp.getZ(), CELL_SIZE);
            grids.computeIfAbsent(sp.level(), k -> new HashMap<>())
                .computeIfAbsent(key, k -> new ArrayList<>(4))
                .add(p);
        }

        int rayBudget = Math.max(8, antiEsp.maxRaycastsPerUpdate);
        int start = viewerCursor % n;
        for (int idx = 0; idx < n && rayBudget > 0; idx++) {
            int vi = (start + idx) % n;
            Player viewer = onlineScratch.get(vi);
            ServerPlayer vsp = ((CraftPlayer) viewer).getHandle();
            GameType vgt = vsp.gameMode.getGameModeForPlayer();
            boolean viewerExempt = (vgt == GameType.CREATIVE || vgt == GameType.SPECTATOR);
            Vec3 vEye = vsp.getEyePosition();
            ServerLevel vLevel = vsp.level();
            var worldGrid = grids.get(vLevel);
            if (worldGrid == null) continue;

            int vcx = (int) Math.floor(vsp.getX() / CELL_SIZE);
            int vcz = (int) Math.floor(vsp.getZ() / CELL_SIZE);

            boolean completedViewer = true;
            for (int dx = -cellRadius; dx <= cellRadius && rayBudget > 0; dx++) {
                for (int dz = -cellRadius; dz <= cellRadius && rayBudget > 0; dz++) {
                    long ckey = (((long) (vcx + dx)) << 32) | ((vcz + dz) & 0xFFFFFFFFL);
                    var bucket = worldGrid.get(ckey);
                    if (bucket == null) continue;
                    for (Player target : bucket) {
                        if (rayBudget <= 0) {
                            completedViewer = false;
                            break;
                        }
                        if (viewer.equals(target)) continue;
                        ServerPlayer tsp = ((CraftPlayer) target).getHandle();
                        double distSq = vsp.distanceToSqr(tsp);
                        boolean occluded = false;
                        if (!viewerExempt && distSq > minSq && distSq <= maxSq) {
                            rayBudget--;
                            Vec3 tEye = tsp.getEyePosition();
                            Vec3 tFeet = new Vec3(tsp.getX(), tsp.getY() + 0.3, tsp.getZ());
                            boolean eyeBlocked = vLevel.clip(new ClipContext(vEye, tEye, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, vsp)).getType() == HitResult.Type.BLOCK;
                            boolean feetBlocked = eyeBlocked && vLevel.clip(new ClipContext(vEye, tFeet, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, vsp)).getType() == HitResult.Type.BLOCK;
                            occluded = eyeBlocked && feetBlocked;
                        }
                        AntiEspState.Transition tr = antiEsp.update(viewer.getUniqueId(), target.getUniqueId(), distSq, occluded);
                        if (tr == AntiEspState.Transition.HIDE) {
                            viewer.hideEntity(plugin, target);
                        } else if (tr == AntiEspState.Transition.SHOW) {
                            viewer.showEntity(plugin, target);
                        }
                    }
                }
            }
            viewerCursor = completedViewer ? ((vi + 1) % n) : vi;
        }
    }

    void revealAllAndClear(AntiEspState antiEsp) {
        if (antiEsp == null) return;
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            for (Player target : Bukkit.getOnlinePlayers()) {
                if (!viewer.equals(target) && antiEsp.isHidden(viewer.getUniqueId(), target.getUniqueId())) {
                    viewer.showEntity(plugin, target);
                }
            }
        }
        antiEsp.clear();
        grids.clear();
        onlineScratch.clear();
    }
}
