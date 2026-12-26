package dev.trongphu.verifier.probe;

import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.hook.ListenerHooks;
import dev.trongphu.verifier.session.SessionManager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.server.ServerCommandEvent;

/** Turns server events into reactions. Causal when the target's handler is on the call stack. */
public final class ReactionListener implements Listener {
    private final SessionManager manager;

    public ReactionListener(SessionManager manager) { this.manager = manager; }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        var cause = event.getCause();
        if (cause != PlayerTeleportEvent.TeleportCause.PLUGIN && cause != PlayerTeleportEvent.TeleportCause.UNKNOWN) return;
        manager.observed(ListenerHooks.current(), event.getPlayer().getUniqueId(), event.getPlayer().getName(),
                ReactionType.SETBACK_TELEPORT, "teleport " + cause);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        ListenerHooks hooks = ListenerHooks.current();
        // vanilla knockback also fires this event: only count it when the target caused it
        if (hooks != null) manager.observed(hooks, event.getPlayer().getUniqueId(), event.getPlayer().getName(),
                ReactionType.VELOCITY_OVERRIDE, "velocity " + event.getVelocity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKick(PlayerKickEvent event) {
        var cause = event.getCause();
        manager.observed(ListenerHooks.current(), event.getPlayer().getUniqueId(), event.getPlayer().getName(),
                cause == PlayerKickEvent.Cause.BANNED ? ReactionType.BAN : ReactionType.KICK, "kick " + cause);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onConsoleCommand(ServerCommandEvent event) {
        manager.observedText(event.getCommand(), ReactionType.COMMAND_EXEC, "log");
    }
}
