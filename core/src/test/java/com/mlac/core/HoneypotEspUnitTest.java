package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class HoneypotEspUnitTest {

    @Test
    void detectsHiddenBaitAttackAndExpiry() {
        HoneypotEspTrap trap = new HoneypotEspTrap();
        long now = 1_000_000L;
        int id = HoneypotEspTrap.allocateEntityId();

        assertTrue(trap.canSpawn(now));
        trap.recordSpawn(id, UUID.randomUUID(), 20.0, 64.0, 0.0, now);
        assertTrue(trap.isActive());

        // Real entity attack -> ignored
        assertNull(trap.onAttack(42));
        // Fake hidden entity attack -> instant alert + cleared
        String alert = trap.onAttack(id);
        assertNotNull(alert);
        assertTrue(alert.contains("HONEYPOT:ESP"));
        assertFalse(trap.isActive());

        // Second spawn: attacking after gaining line of sight must clear silently with zero alert
        int id2 = HoneypotEspTrap.allocateEntityId();
        trap.recordSpawn(id2, UUID.randomUUID(), -20.0, 64.0, 0.0, now + 40_000L);
        assertTrue(trap.matchesActive(id2));
        assertTrue(trap.distanceSq(-12.0, 64.0, 0.0) >= 64.0);
        assertNull(trap.onAttack(id2, false));
        assertFalse(trap.isActive());

        // Third spawn expires after LIFETIME_MS
        int id3 = HoneypotEspTrap.allocateEntityId();
        trap.recordSpawn(id3, UUID.randomUUID(), -20.0, 64.0, 0.0, now + 80_000L);
        assertEquals(-1, trap.pollExpired(now + 82_000L));
        assertEquals(id3, trap.pollExpired(now + 87_000L));
        assertFalse(trap.isActive());
    }

    @Test
    void randomizedIdsAndSpawnOffsetsAvoidFixedFingerprints() {
        // IDs blended near viewer ID never collide with in-use IDs and are not stuck in 1.9B range
        int refId = 2500;
        int idA = HoneypotEspTrap.allocateEntityIdNear(refId, id -> id == refId || id == 2501);
        int idB = HoneypotEspTrap.allocateEntityIdNear(refId, id -> id == refId || id == idA);
        assertTrue(idA >= 1 && idA != refId && idA != 2501);
        assertTrue(idB >= 1 && idB != refId && idB != idA);
        assertTrue(idA < 1_900_000_000, "Bait ID must not use the old fixed 1.9B fingerprint range");

        // Spawn candidates stay 11-26 blocks away horizontally with varied positions
        double minDist = Double.MAX_VALUE;
        double maxDist = 0.0;
        for (int i = 0; i < 40; i++) {
            HoneypotEspTrap.SpawnCandidate c = HoneypotEspTrap.randomSpawnCandidate(0.0, 64.0, 0.0, 0f);
            double horiz = Math.hypot(c.x(), c.z());
            assertTrue(horiz >= 10.9 && horiz <= 26.1, "Unexpected horiz dist: " + horiz);
            assertTrue(c.y() >= 60.0 && c.y() <= 68.0, "Unexpected y: " + c.y());
            minDist = Math.min(minDist, horiz);
            maxDist = Math.max(maxDist, horiz);
        }
        assertTrue((maxDist - minDist) > 2.0, "Spawn distances should be randomized");
    }
}
