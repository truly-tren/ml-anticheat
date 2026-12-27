package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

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
}
