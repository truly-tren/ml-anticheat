package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class HoneypotUnitTest {

    @Test
    void restoresAdjacentSilentlyAndFlagsDirectBaitHits() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 1_000_000L;

        assertTrue(trap.canPlace(now, 0, -50, 0));
        trap.recordPlaced(8, -50, 3, "deepslate_diamond_ore", now);
        assertEquals(1, trap.activeCount());

        // Legit miner breaking adjacent block (7,-50,3) -> NO alert, restores (8,-50,3)
        var adj = trap.onStartBreak(7, -50, 3);
        assertNull(adj.alertDetail());
        assertEquals(1, adj.positionsToRestore().size());
        assertArrayEquals(new int[]{8, -50, 3}, adj.positionsToRestore().get(0));
        assertEquals(0, trap.activeCount());

        // X-Ray miner turning straight into two separate fake ores -> SUSPECT then CONFIRMED
        trap.recordPlaced(-9, -52, 4, "deepslate_diamond_ore", now + 30_000L);
        var hit1 = trap.onStartBreak(-9, -52, 4);
        assertNotNull(hit1.alertDetail());
        assertTrue(hit1.alertDetail().contains("SUSPECT"));
        assertEquals(1, hit1.positionsToRestore().size());

        trap.recordPlaced(10, -48, -6, "deepslate_diamond_ore", now + 60_000L);
        var hit2 = trap.onStartBreak(10, -48, -6);
        assertNotNull(hit2.alertDetail());
        assertTrue(hit2.alertDetail().contains("CONFIRMED"));
        assertEquals(2, trap.getTotalHits());
    }

    @Test
    void offAxisApproachKeepsBuriedBaitArmedUntilMined() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 2_000_000L;

        // Player mining south (fwdX=0, fwdZ=1) from (0, -50, 0); bait placed 5 blocks east & 4 ahead
        trap.recordPlaced(5, -50, 4, "deepslate_diamond_ore", now, 0.0, 0.0, 0.0, 1.0);

        // X-Ray player turns sideways and breaks the stone block touching the buried bait (4, -50, 4)
        var expose = trap.onStartBreak(4, -50, 4);
        assertNull(expose.alertDetail());
        assertTrue(expose.positionsToRestore().isEmpty(), "Trap must stay armed when approached off-axis");
        assertEquals(1, trap.activeCount());

        // Very next hit on the revealed bait ore catches them red-handed
        var caught = trap.onStartBreak(5, -50, 4);
        assertNotNull(caught.alertDetail());
        assertTrue(caught.alertDetail().contains("HONEYPOT:XRAY"));
        assertEquals(1, caught.positionsToRestore().size());
        assertEquals(0, trap.activeCount());
    }

    @Test
    void multiBlockVeinCountsOnceAndRestoresWholeCluster() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 3_000_000L;

        List<int[]> vein = List.of(
            new int[]{20, -40, 20},
            new int[]{21, -40, 20},
            new int[]{20, -41, 20},
            new int[]{21, -41, 20}
        );
        trap.recordPlacedVein(vein, "deepslate_iron_ore", now, true, 0.0, 0.0, 0.0, 1.0);
        assertEquals(1, trap.activeCount());
        assertEquals(4, trap.activeBlockCount());

        // Direct hit on one block flags ONCE and restores all 4 blocks in the vein
        var hit = trap.onStartBreak(21, -40, 20);
        assertNotNull(hit.alertDetail());
        assertTrue(hit.alertDetail().contains("SUSPECT"));
        assertTrue(hit.alertDetail().contains("4b"));
        assertEquals(4, hit.positionsToRestore().size());
        assertEquals(1, trap.getTotalHits());
        assertEquals(0, trap.activeCount());

        // Mining another coordinate from the already-cleared vein never double-counts
        var second = trap.onStartBreak(20, -41, 20);
        assertNull(second.alertDetail());
        assertEquals(1, trap.getTotalHits());
    }

    @Test
    void adaptsOreFamilyToPlayerMiningDimensionAndYLevel() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 4_000_000L;

        // Player heavily mining iron at Y=10 -> bait selection strongly favors iron
        for (int i = 0; i < 10; i++) {
            trap.recordMinedOre("iron", now + i * 1_000L);
        }
        int ironCount = 0;
        for (int s = 0; s < 100; s++) {
            String pick = trap.pickOreFamily(false, 10, 1000L + s * 7919L, now + 20_000L);
            if ("iron".equals(pick)) ironCount++;
        }
        assertTrue(ironCount >= 60, "Expected iron miner baits to heavily favor iron, got " + ironCount + "/100");

        // At Y=40 overworld, diamond must never spawn (vanilla distribution)
        for (int s = 0; s < 100; s++) {
            assertNotEquals("diamond", trap.pickOreFamily(false, 40, s * 131L, now + 20_000L));
        }

        // In Nether at Y=15, only Nether ores spawn
        for (int s = 0; s < 50; s++) {
            String nPick = trap.pickOreFamily(true, 15, s * 97L, now + 20_000L);
            assertTrue(
                nPick.equals("ancient_debris") || nPick.equals("nether_gold") || nPick.equals("nether_quartz"),
                "Unexpected Nether bait ore: " + nPick
            );
        }
    }

    @Test
    void scattersMultipleVeinsAndTracksSeededChunks() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 5_000_000L;

        trap.recordPlacedVein(List.of(new int[]{20, -30, 0}), "deepslate_diamond_ore", now, true, 0, 0, 0, 1);
        assertTrue(trap.isTooCloseToExistingVein(25, -30, 0));
        assertFalse(trap.isTooCloseToExistingVein(36, -30, 0));

        assertFalse(trap.hasSeededChunk(2, 3));
        trap.markChunkSeeded(2, 3);
        assertTrue(trap.hasSeededChunk(2, 3));

        // Chunk packet injection rejects too-close chunks (<20b) and already-seeded chunks
        assertFalse(trap.canInjectChunk(0, 0, 8.0, -40.0, 8.0));
        assertFalse(trap.canInjectChunk(2, 3, 0.0, -40.0, 0.0));
        assertTrue(trap.canInjectChunk(4, 0, 0.0, -40.0, 0.0));
    }

    @Test
    void explosionClearsNearbyAndCraterWallBaitVeinsWithoutFalseFlags() {
        HoneypotOreTrap trap = new HoneypotOreTrap();
        long now = 6_000_000L;

        // Near bed-blast crater (radius=5 -> clear radius=9): 2-block vein 7 blocks away
        trap.recordPlacedVein(
            List.of(new int[]{7, 15, 0}, new int[]{8, 15, 0}),
            "ancient_debris", now, true, 0, 0, 1, 0
        );
        // Far unaffected vein 40 blocks away
        trap.recordPlacedVein(
            List.of(new int[]{40, 15, 0}, new int[]{41, 15, 0}),
            "ancient_debris", now, true, 0, 0, 1, 0
        );

        var restored = trap.onExplosion(0.5, 15.5, 0.5, 5.0f);
        assertEquals(2, restored.size(), "Expected the entire crater-side vein to be restored");
        assertEquals(1, trap.activeCount(), "Far vein must remain active");

        // Mining the cleared coordinate after the explosion must never flag
        var afterBlast = trap.onStartBreak(7, 15, 0);
        assertNull(afterBlast.alertDetail());
        assertEquals(0, trap.getTotalHits());
    }
}
