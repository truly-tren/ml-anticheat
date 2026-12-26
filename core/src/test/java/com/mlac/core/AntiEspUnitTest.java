package com.mlac.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class AntiEspUnitTest {

    @Test
    void respectsMinDistanceHysteresisAndInstantUnhide() {
        AntiEspState esp = new AntiEspState();
        UUID v = UUID.randomUUID();
        UUID t = UUID.randomUUID();

        // Within minDistance (16b) -> never hides even if occluded
        assertEquals(AntiEspState.Transition.NO_CHANGE, esp.update(v, t, 100.0, true));
        assertEquals(AntiEspState.Transition.NO_CHANGE, esp.update(v, t, 100.0, true));
        assertFalse(esp.isHidden(v, t));

        // Beyond minDistance (30b => distSq=900): requires 2 consecutive occluded checks
        assertEquals(AntiEspState.Transition.NO_CHANGE, esp.update(v, t, 900.0, true));
        assertEquals(AntiEspState.Transition.HIDE, esp.update(v, t, 900.0, true));
        assertTrue(esp.isHidden(v, t));
        assertEquals(1, esp.totalHiddenPairs());

        // Becoming visible unhides immediately
        assertEquals(AntiEspState.Transition.SHOW, esp.update(v, t, 900.0, false));
        assertFalse(esp.isHidden(v, t));
        assertEquals(0, esp.totalHiddenPairs());
    }
}
