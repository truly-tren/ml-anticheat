package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import org.junit.jupiter.api.Test;

class SpecialistsUnitTest {

    @Test
    void xrayIgnoresCavingAndSingleVeinButCatchesHiddenTunneling() {
        MiningBehaviorTracker tracker = new MiningBehaviorTracker();
        long now = 1_000_000L;

        // 1. Mining 12 exposed diamond ores in caves -> ZERO alerts
        for (int i = 0; i < 12; i++) {
            assertNull(tracker.onBlockMined(
                MiningBehaviorTracker.BlockClass.RARE_DIAMOND,
                i * 15, -40, 0, false, now + i * 1000L
            ));
        }

        // 2. Mining 8 hidden diamond blocks inside ONE single vein (<=5 block radius) -> ZERO alerts
        for (int i = 0; i < 8; i++) {
            assertNull(tracker.onBlockMined(
                MiningBehaviorTracker.BlockClass.RARE_DIAMOND,
                100 + (i % 2), -50 + (i / 4), (i / 2) % 2, true, now + 20_000L + i * 500L
            ));
        }

        // 3. Tunneling straight into 4 separate completely enclosed rare ore veins -> ALERTS
        String alert = null;
        for (int v = 0; v < 4; v++) {
            for (int s = 0; s < 10; s++) {
                tracker.onBlockMined(MiningBehaviorTracker.BlockClass.STONE_FILLER, 200 + v * 20 + s, -52, 0, true, now + 40_000L + v * 5000L + s * 200L);
            }
            String res = tracker.onBlockMined(
                MiningBehaviorTracker.BlockClass.RARE_DIAMOND,
                200 + v * 20 + 11, -52, 0, true, now + 40_000L + v * 5000L + 3000L
            );
            if (res != null) alert = res;
        }
        assertNotNull(alert, "Expected XRAY alert after tunneling into 4 separate hidden diamond veins");
        assertTrue(alert.startsWith("XRAY"));
    }

    @Test
    void baritoneDetectorIgnoresHumanAndCatchesVoxelCenteredBot() {
        BaritoneDetector human = new BaritoneDetector();
        Random rng = new Random(7);
        double hx = 0.22;
        float hyaw = 13.4f, hpitch = 2.1f;
        for (int t = 0; t < 200; t++) {
            hx += 0.20 + rng.nextGaussian() * 0.03;
            hyaw += (float) (rng.nextGaussian() * 2.5);
            hpitch += (float) (rng.nextGaussian() * 0.8);
            double z = 10.2 + Math.sin(t / 9.0) * 0.25;
            assertNull(human.tick(hx, z, hyaw, hpitch, 0.21 + Math.abs(rng.nextGaussian() * 0.03), true, false, false, false, 1000L + t * 50L));
        }

        BaritoneDetector bot = new BaritoneDetector();
        double bz = 0.0;
        String alert = null;
        for (int t = 0; t < 200; t++) {
            bz += 0.22;
            // Locked squarely on voxel center x=0.5, cardinal yaw=0.0, pitch=0.0, constant speed
            String res = bot.tick(10.50, bz, 0.0f, 0.0f, 0.22, true, false, false, false, 1000L + t * 50L);
            if (res != null) alert = res;
        }
        assertNotNull(alert, "Expected BARITONE alert on robotic voxel-centered cardinal bot");
        assertTrue(alert.startsWith("BARITONE"));
    }
}
