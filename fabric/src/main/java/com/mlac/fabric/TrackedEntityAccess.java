package com.mlac.fabric;

import net.minecraft.server.level.ServerPlayer;

public interface TrackedEntityAccess {
    void mlac$updatePlayer(ServerPlayer viewer);
}
