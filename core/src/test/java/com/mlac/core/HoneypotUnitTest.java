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
}
