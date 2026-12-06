package com.argutus.market.gui;

import com.argutus.market.logic.HubGrid;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Per-player hub state: isolation, per-panel pages, selection, and the arm lifecycle. */
class HubSessionTest {

    @Test
    void stateIsPerPlayerAndPerPanel() {
        HubSession sessions = new HubSession();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        HubSession.State sa = sessions.of(a);
        HubSession.State sb = sessions.of(b);
        assertNotSame(sa, sb);
        sa.page("board", 3);
        sa.page("ench", 1);
        assertEquals(3, sa.page("board"));
        assertEquals(1, sa.page("ench"));
        assertEquals(0, sb.page("board")); // untouched player starts at page 0 everywhere
        sa.view("item");
        sa.selectedKey("DIAMOND");
        assertEquals("item", sa.view());
        assertEquals("DIAMOND", sa.selectedKey());
        assertEquals("board", sb.view());
    }

    @Test
    void armSetsAndClearsAndQuitDropsTheState() {
        HubSession sessions = new HubSession();
        UUID a = UUID.randomUUID();
        HubSession.State s = sessions.of(a);
        assertNull(s.arm());
        HubGrid.Arm arm = new HubGrid.Arm("buy", "DIAMOND", 1, 5.0, true, null, 123);
        s.arm(arm);
        assertEquals(arm, s.arm());
        s.clearArm();
        assertNull(s.arm());
        s.arm(arm);
        sessions.clear(a);
        assertNull(sessions.peek(a));
    }
}
