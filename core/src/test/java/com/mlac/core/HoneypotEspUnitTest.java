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
}
