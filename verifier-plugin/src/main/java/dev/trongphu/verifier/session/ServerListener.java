package dev.trongphu.verifier.session;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.PluginDisableEvent;

public final class ServerListener implements Listener {
    private final SessionManager manager;

    public ServerListener(SessionManager manager) { this.manager = manager; }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) { manager.context().track(event.getPlayer()); }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        manager.playerDisconnected(event.getPlayer().getUniqueId(), event.getPlayer().getName(), "PlayerQuitEvent");
        manager.context().forget(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        var cause = event.getCause();
        if (cause == PlayerTeleportEvent.TeleportCause.PLUGIN || cause == PlayerTeleportEvent.TeleportCause.UNKNOWN) {
            manager.inferAction(event.getPlayer().getUniqueId(), "setback?", "teleport " + cause);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKick(PlayerKickEvent event) {
        manager.inferAction(event.getPlayer().getUniqueId(), "kick/ban", String.valueOf(event.getCause()));
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) { manager.targetDisabled(event.getPlugin()); }
}
