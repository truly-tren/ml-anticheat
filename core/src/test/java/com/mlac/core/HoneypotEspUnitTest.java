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

        // Second spawn expires after LIFETIME_MS
        int id2 = HoneypotEspTrap.allocateEntityId();
        trap.recordSpawn(id2, UUID.randomUUID(), -20.0, 64.0, 0.0, now + 40_000L);
        assertEquals(-1, trap.pollExpired(now + 42_000L));
        assertEquals(id2, trap.pollExpired(now + 47_000L));
        assertFalse(trap.isActive());
    }
}
