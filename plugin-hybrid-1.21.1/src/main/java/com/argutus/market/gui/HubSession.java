package com.argutus.market.gui;

import com.argutus.market.logic.HubGrid;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-player hub state (the NPCs hub's shape): the open view,
 * each panel's page, the selected key, and the armed quote. Pure
 * state — no Bukkit types — so the session discipline is unit
 * testable. Cleared on quit by the hub listener.
 */
public final class HubSession {

    /** Which view family the player has open: board | item | xp | enchants | enchant. */
    public static final class State {
        private String view = "board";
        private final Map<String, Integer> pages = new ConcurrentHashMap<>();
        private String selectedKey;
        private HubGrid.Arm arm;

        public String view() { return view; }
        public void view(String v) { this.view = v; }

        public int page(String panel) { return pages.getOrDefault(panel, 0); }
        public void page(String panel, int p) { pages.put(panel, Math.max(0, p)); }

        public String selectedKey() { return selectedKey; }
        public void selectedKey(String key) { this.selectedKey = key; }

        public HubGrid.Arm arm() { return arm; }
        public void arm(HubGrid.Arm a) { this.arm = a; }
        public void clearArm() { this.arm = null; }
    }

    private final Map<UUID, State> states = new ConcurrentHashMap<>();

    public State of(UUID player) { return states.computeIfAbsent(player, u -> new State()); }

    public State peek(UUID player) { return states.get(player); }

    public void clear(UUID player) { states.remove(player); }
}
