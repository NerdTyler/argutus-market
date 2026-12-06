package com.argutus.market.gui;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * A one-shot chat question for the hub's custom-amount flows —
 * the NPCs hub's prompt discipline, ported: ask → the next chat
 * line is the answer (60s TTL; "cancel" bails; expiry is swept
 * every 100 ticks; quitting disarms; a new prompt supersedes the
 * old without running its cancel). Chat arrives async; callbacks
 * re-dispatch onto the server thread.
 */
public final class ChatPrompt implements Listener {

    public static final long TTL_MILLIS = 60_000;

    private record Pending(Consumer<String> onAnswer, Runnable onCancel, long expiresAtMillis) {}

    private final JavaPlugin plugin;
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public ChatPrompt(JavaPlugin plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::sweepExpired, 100L, 100L);
    }

    /** Ask: closes the player's inventory, prints the question, and waits for one chat line. */
    public void ask(Player player, String prompt, Consumer<String> onAnswer, Runnable onCancel) {
        pending.put(player.getUniqueId(), new Pending(onAnswer, onCancel, System.currentTimeMillis() + TTL_MILLIS));
        player.closeInventory();
        player.sendMessage(prompt);
        player.sendMessage("§8⏳ Waiting for your answer — type it in chat, or §fcancel§8. (Expires in 60 seconds)");
    }

    public boolean isPending(UUID player) { return pending.containsKey(player); }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        Pending p = pending.remove(event.getPlayer().getUniqueId());
        if (p == null) return;
        event.setCancelled(true);
        String text = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (text.equalsIgnoreCase("cancel")) {
                player.sendMessage("§7Cancelled.");
                p.onCancel().run();
            } else {
                p.onAnswer().accept(text);
            }
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pending.remove(event.getPlayer().getUniqueId());
    }

    private void sweepExpired() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(e -> {
            if (e.getValue().expiresAtMillis() > now) return false;
            Player p = Bukkit.getPlayer(e.getKey());
            if (p != null) p.sendMessage("§7That prompt expired.");
            return true;
        });
    }
}
