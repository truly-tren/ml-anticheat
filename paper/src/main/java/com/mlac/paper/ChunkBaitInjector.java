package com.mlac.paper;

import com.mlac.core.HoneypotOreTrap;
import com.mlac.core.PlayerTelemetryState;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;

/**
 * Zero-pop-in outbound chunk-packet bait injector for PaperMC 26.4.1.
 *
 * Operates strictly on a copied byte[] inside the outgoing ClientboundLevelChunkWithLightPacket
 * (never touches ServerLevel chunks or mutates shared buffers), so it is 100% thread-safe on
 * Netty threads and produces ZERO visual pop-in even at full X-Ray render distance.
 */
final class ChunkBaitInjector {
    private static final Logger LOGGER = Logger.getLogger("MLAntiCheat");
    private static final AtomicLong FAILURE_COUNT = new AtomicLong();
    private static final Field BUFFER_FIELD;
    private static final Field HEIGHTMAPS_FIELD;
    private static final Field BLOCK_ENTITIES_FIELD;
    private static final Constructor<ClientboundLevelChunkPacketData> DATA_CTOR;
    private static final boolean AVAILABLE;

    static {
        Field buf = null;
        Field hm = null;
        Field be = null;
        Constructor<ClientboundLevelChunkPacketData> ctor = null;
        boolean ok = false;
        try {
            buf = ClientboundLevelChunkPacketData.class.getDeclaredField("buffer");
            buf.setAccessible(true);
            hm = ClientboundLevelChunkPacketData.class.getDeclaredField("heightmaps");
            hm.setAccessible(true);
            be = ClientboundLevelChunkPacketData.class.getDeclaredField("blockEntitiesData");
            be.setAccessible(true);
            ctor = ClientboundLevelChunkPacketData.class.getDeclaredConstructor(Map.class, byte[].class, List.class);
            ctor.setAccessible(true);
            ok = true;
        } catch (Throwable t) {
            LOGGER.warning("[MLAC] ChunkBaitInjector disabled — reflection lookup failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            ok = false;
        }
        BUFFER_FIELD = buf;
        HEIGHTMAPS_FIELD = hm;
        BLOCK_ENTITIES_FIELD = be;
        DATA_CTOR = ctor;
        AVAILABLE = ok;
    }

    private ChunkBaitInjector() {}

    static ClientboundLevelChunkWithLightPacket maybeInject(
        ClientboundLevelChunkWithLightPacket pkt,
        PlayerTelemetryState.NettySnapshot snap,
        java.util.UUID playerId,
        HoneypotOreTrap trap,
        long nowMs
    ) {
        if (!AVAILABLE || pkt == null || snap == null || trap == null) return pkt;
        if (!(snap.chunkContainerFactory() instanceof PalettedContainerFactory factory)) return pkt;
        boolean isNether = snap.isNether();
        if (!isNether && !snap.isOverworld()) return pkt;

        double py = snap.y();
        if (isNether ? py > 115.0 : py > 80.0) return pkt;

        int chunkX = pkt.x();
        int chunkZ = pkt.z();
        if (!trap.canInjectChunk(chunkX, chunkZ, snap.x(), py, snap.z())) return pkt;

        int minY = snap.minY();
        int sectionCount = snap.sectionCount();
        int targetMinY = isNether ? 8 : Math.max(minY + 4, -58);
        int targetMaxY = isNether ? 108 : 54;

        int minSecIdx = Math.max(0, (targetMinY - minY) >> 4);
        int maxSecIdx = Math.min(sectionCount - 1, (targetMaxY - minY) >> 4);
        if (minSecIdx > maxSecIdx) return pkt;

        long seed = nowMs ^ (((long) chunkX * 341873128712L) ^ ((long) chunkZ * 132897987541L)) ^ playerId.getMostSignificantBits();
        int targetSecIdx = minSecIdx + (int) Math.floorMod(seed, (maxSecIdx - minSecIdx + 1));

        ByteBuf inWrap = null;
        ByteBuf outBuf = null;
        try {
            ClientboundLevelChunkPacketData origData = pkt.chunkData();
            byte[] raw = (byte[]) BUFFER_FIELD.get(origData);
            if (raw == null || raw.length < 64) return pkt;

            inWrap = Unpooled.wrappedBuffer(raw);
            FriendlyByteBuf in = new FriendlyByteBuf(inWrap);

            int statesStart = -1;
            int biomesStart = -1;
            PalettedContainer<BlockState> targetStates = null;
            PalettedContainer<BlockState> skipStates = factory.createForBlockStates();
            var skipBiomes = factory.createForBiomes();

            for (int si = 0; si <= targetSecIdx; si++) {
                if (in.readableBytes() < 6) return pkt;
                in.readShort(); // nonEmptyBlockCount (unchanged: stone -> ore)
                in.readShort(); // fluidCount (unchanged: stone -> ore)
                if (si == targetSecIdx) {
                    statesStart = in.readerIndex();
                    targetStates = factory.createForBlockStates();
                    targetStates.read(in);
                    biomesStart = in.readerIndex();
                    break;
                } else {
                    skipStates.read(in);
                    skipBiomes.read(in);
                }
            }

            if (targetStates == null || statesStart < 0 || biomesStart <= statesStart) {
                return pkt;
            }

            int secBaseY = minY + (targetSecIdx << 4);
            int baseWorldX = chunkX << 4;
            int baseWorldZ = chunkZ << 4;

            // Pick a fully enclosed anchor inside [2..13] so every 6-neighbor check stays in-section
            int anchorLx = -1, anchorLy = -1, anchorLz = -1;
            for (int attempt = 0; attempt < 20; attempt++) {
                long s = mix64(seed + attempt * 0x9E3779B97F4A7C15L);
                int lx = 2 + (int) Math.floorMod(s >>> 0, 12);
                int ly = 2 + (int) Math.floorMod(s >>> 16, 12);
                int lz = 2 + (int) Math.floorMod(s >>> 32, 12);
                int wy = secBaseY + ly;
                if (wy < targetMinY || wy > targetMaxY) continue;
                if (isFullyHiddenStone(targetStates, lx, ly, lz)) {
                    anchorLx = lx;
                    anchorLy = ly;
                    anchorLz = lz;
                    break;
                }
            }
            if (anchorLx < 0) {
                trap.markChunkSeeded(chunkX, chunkZ);
                return pkt;
            }

            int anchorWx = baseWorldX + anchorLx;
            int anchorWy = secBaseY + anchorLy;
            int anchorWz = baseWorldZ + anchorLz;
            if (trap.isTooCloseToExistingVein(anchorWx, anchorWy, anchorWz)) {
                trap.markChunkSeeded(chunkX, chunkZ);
                return pkt;
            }

            String family = trap.pickOreFamily(isNether, anchorWy, seed, nowMs);
            int targetSize = HoneypotOreTrap.targetVeinSize(family, seed);
            Direction[] dirs = Direction.values();

            List<int[]> localVein = new ArrayList<>(targetSize);
            List<int[]> worldVein = new ArrayList<>(targetSize);
            localVein.add(new int[]{anchorLx, anchorLy, anchorLz});
            worldVein.add(new int[]{anchorWx, anchorWy, anchorWz});

            for (int grow = 0; grow < targetSize * 3 && localVein.size() < targetSize; grow++) {
                long gs = mix64(seed + 1009L + grow * 0xBF58476D1CE4E5B9L);
                int[] base = localVein.get((int) Math.floorMod(gs, localVein.size()));
                Direction d = dirs[(int) Math.floorMod(gs >>> 16, dirs.length)];
                int nx = base[0] + d.getStepX();
                int ny = base[1] + d.getStepY();
                int nz = base[2] + d.getStepZ();
                if (nx < 1 || nx > 14 || ny < 1 || ny > 14 || nz < 1 || nz > 14) continue;
                int nwy = secBaseY + ny;
                if (nwy < targetMinY || nwy > targetMaxY) continue;
                boolean dup = false;
                for (int[] c : localVein) {
                    if (c[0] == nx && c[1] == ny && c[2] == nz) { dup = true; break; }
                }
                if (dup || !isFullyHiddenStone(targetStates, nx, ny, nz)) continue;
                localVein.add(new int[]{nx, ny, nz});
                worldVein.add(new int[]{baseWorldX + nx, nwy, baseWorldZ + nz});
            }

            if (localVein.size() < HoneypotOreTrap.minVeinSize(family)) {
                trap.markChunkSeeded(chunkX, chunkZ);
                return pkt;
            }

            BlockState anchorHost = targetStates.get(anchorLx, anchorLy, anchorLz);
            boolean anchorDeep = anchorHost.is(Blocks.DEEPSLATE) || anchorHost.is(Blocks.TUFF) || anchorWy < 0;
            String oreName = isNether
                ? (family.equals("ancient_debris") ? "ancient_debris" : family + "_ore")
                : (anchorDeep ? "deepslate_" + family + "_ore" : family + "_ore");

            for (int[] c : localVein) {
                BlockState host = targetStates.get(c[0], c[1], c[2]);
                targetStates.set(c[0], c[1], c[2], fakeOreStateFor(family, host, secBaseY + c[1]));
            }

            outBuf = Unpooled.buffer(raw.length + 256);
            FriendlyByteBuf out = new FriendlyByteBuf(outBuf);
            out.writeBytes(raw, 0, statesStart);
            targetStates.write(out);
            out.writeBytes(raw, biomesStart, raw.length - biomesStart);

            byte[] newRaw = new byte[outBuf.readableBytes()];
            outBuf.readBytes(newRaw);

            @SuppressWarnings("unchecked")
            Map<net.minecraft.world.level.levelgen.Heightmap.Types, long[]> heightmaps =
                (Map<net.minecraft.world.level.levelgen.Heightmap.Types, long[]>) HEIGHTMAPS_FIELD.get(origData);
            @SuppressWarnings("unchecked")
            List<?> blockEntities = (List<?>) BLOCK_ENTITIES_FIELD.get(origData);

            ClientboundLevelChunkPacketData newData = DATA_CTOR.newInstance(heightmaps, newRaw, blockEntities);
            double yawRad = Math.toRadians(snap.yaw());
            double fwdX = -Math.sin(yawRad);
            double fwdZ = Math.cos(yawRad);
            trap.recordPlacedVein(worldVein, oreName, nowMs, true, snap.x(), snap.z(), fwdX, fwdZ);
            trap.markChunkSeeded(chunkX, chunkZ);
            return new ClientboundLevelChunkWithLightPacket(chunkX, chunkZ, newData, pkt.lightData());
        } catch (Throwable t) {
            long n = FAILURE_COUNT.incrementAndGet();
            if (n == 1L || (n % 1000L) == 0L) {
                LOGGER.warning("[MLAC] ChunkBaitInjector failed (" + n + "x): " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            return pkt;
        } finally {
            if (inWrap != null) inWrap.release();
            if (outBuf != null) outBuf.release();
        }
    }

    private static boolean isFullyHiddenStone(PalettedContainer<BlockState> states, int lx, int ly, int lz) {
        if (!isStoneFiller(states.get(lx, ly, lz))) return false;
        for (Direction d : Direction.values()) {
            BlockState adj = states.get(lx + d.getStepX(), ly + d.getStepY(), lz + d.getStepZ());
            if (adj.isAir() || !adj.canOcclude()) return false;
        }
        return true;
    }

    private static boolean isStoneFiller(BlockState bs) {
        return bs.is(Blocks.STONE) || bs.is(Blocks.DEEPSLATE) || bs.is(Blocks.NETHERRACK)
            || bs.is(Blocks.TUFF) || bs.is(Blocks.GRANITE) || bs.is(Blocks.DIORITE)
            || bs.is(Blocks.ANDESITE) || bs.is(Blocks.BLACKSTONE) || bs.is(Blocks.BASALT);
    }

    private static BlockState fakeOreStateFor(String family, BlockState hostState, int y) {
        boolean deep = hostState.is(Blocks.DEEPSLATE) || hostState.is(Blocks.TUFF) || y < 0;
        return switch (family) {
            case "diamond" -> (deep ? Blocks.DEEPSLATE_DIAMOND_ORE : Blocks.DIAMOND_ORE).defaultBlockState();
            case "iron" -> (deep ? Blocks.DEEPSLATE_IRON_ORE : Blocks.IRON_ORE).defaultBlockState();
            case "gold" -> (deep ? Blocks.DEEPSLATE_GOLD_ORE : Blocks.GOLD_ORE).defaultBlockState();
            case "redstone" -> (deep ? Blocks.DEEPSLATE_REDSTONE_ORE : Blocks.REDSTONE_ORE).defaultBlockState();
            case "lapis" -> (deep ? Blocks.DEEPSLATE_LAPIS_ORE : Blocks.LAPIS_ORE).defaultBlockState();
            case "copper" -> (deep ? Blocks.DEEPSLATE_COPPER_ORE : Blocks.COPPER_ORE).defaultBlockState();
            case "emerald" -> (deep ? Blocks.DEEPSLATE_EMERALD_ORE : Blocks.EMERALD_ORE).defaultBlockState();
            case "coal" -> (deep ? Blocks.DEEPSLATE_COAL_ORE : Blocks.COAL_ORE).defaultBlockState();
            case "ancient_debris" -> Blocks.ANCIENT_DEBRIS.defaultBlockState();
            case "nether_gold" -> Blocks.NETHER_GOLD_ORE.defaultBlockState();
            case "nether_quartz" -> Blocks.NETHER_QUARTZ_ORE.defaultBlockState();
            default -> (deep ? Blocks.DEEPSLATE_IRON_ORE : Blocks.IRON_ORE).defaultBlockState();
        };
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
