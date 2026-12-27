package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AttributeSwapUnitTest {

    @Test
    void detectsRepeatedPacketSandwichAttributeSwaps() {
        AttributeSwapDetector det = new AttributeSwapDetector();
        long t = 1_000_000_000L;

        // Initialize starting slot 0 (sword)
        assertNull(det.onSlotChange(0, t, 30f, 10f));

        String alert = null;
        for (int i = 1; i <= 4; i++) {
            long base = t + i * 500_000_000L; // 500ms between attacks
            assertNull(det.onSlotChange(4, base, 30f, 10f));               // swap to mace
            det.onAttack(base + 1_000_000L, 30f, 10f);                     // attack +1ms
            String res = det.onSlotChange(0, base + 2_000_000L, 30f, 10f); // swap back +2ms
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.contains("packet-sandwich"));
    }

    @Test
    void ignoresLegitSwapsHighPingLagAndTcpBursts() {
        AttributeSwapDetector det = new AttributeSwapDetector();
        long t = 2_000_000_000L;
        assertNull(det.onSlotChange(0, t, 40f, 12f));

        // 1. Slow/varied human mace swaps (80-220ms round trip) -> never flag
        long[] humanRoundTrips = {85_000_000L, 140_000_000L, 210_000_000L, 95_000_000L, 175_000_000L, 120_000_000L};
        for (int i = 0; i < humanRoundTrips.length; i++) {
            long base = t + (i + 1) * 700_000_000L;
            assertNull(det.onSlotChange(4, base, 40f, 12f));
            det.onAttack(base + 40_000_000L, 40f, 12f);
            assertNull(det.onSlotChange(0, base + humanRoundTrips[i], 40f, 12f));
        }

        // 2. High ping (> 250ms) packet sandwich -> ignored
        for (int i = 0; i < 6; i++) {
            long base = t + (i + 10) * 500_000_000L;
            assertNull(det.onSlotChange(4, base, 350f, 12f));
            det.onAttack(base + 1_000_000L, 350f, 12f);
            assertNull(det.onSlotChange(0, base + 2_000_000L, 350f, 12f));
        }

        // 3. Single TCP lag burst (all 5 swaps arrive 10ms apart) -> counts at most once
        long burst = t + 10_000_000_000L;
        for (int i = 0; i < 5; i++) {
            long base = burst + i * 10_000_000L;
            assertNull(det.onSlotChange(4, base, 40f, 12f));
            det.onAttack(base + 1_000_000L, 40f, 12f);
            assertNull(det.onSlotChange(0, base + 2_000_000L, 40f, 12f));
        }
    }

    @Test
    void detectsRoboticLowVarianceMacroSwaps() {
        AttributeSwapDetector det = new AttributeSwapDetector();
        long t = 3_000_000_000L;
        assertNull(det.onSlotChange(0, t, 30f, 10f));

        String alert = null;
        for (int i = 1; i <= 5; i++) {
            long base = t + i * 600_000_000L;
            assertNull(det.onSlotChange(3, base, 30f, 10f));
            det.onAttack(base + 15_000_000L, 30f, 10f);
            String res = det.onSlotChange(0, base + 30_000_000L + (i % 2) * 1_000_000L, 30f, 10f);
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.contains("macro-timing"));
    }

    @Test
    void detectsRandomizedJitterAttributeSwapMacros() {
        AttributeSwapDetector det = new AttributeSwapDetector();
        long t = 4_000_000_000L;
        assertNull(det.onSlotChange(0, t, 30f, 10f));

        // High variance (9..26ms) bypasses stddev<=6ms, but 7/8 <= 28ms is still macro-fast
        long[] jitteredMs = {9, 25, 11, 26, 13, 24, 10, 22};
        String alert = null;
        for (int i = 0; i < jitteredMs.length; i++) {
            long base = t + (i + 1) * 550_000_000L;
            assertNull(det.onSlotChange(2, base, 30f, 10f));
            det.onAttack(base + (jitteredMs[i] / 2) * 1_000_000L, 30f, 10f);
            String res = det.onSlotChange(0, base + jitteredMs[i] * 1_000_000L, 30f, 10f);
            if (res != null) alert = res;
        }
        assertNotNull(alert);
        assertTrue(alert.contains("jittered-macro"));
    }
}
