package dev.trongphu.verifier.adapter;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.logging.Level;

/** Listens to any Bukkit event by class name. Used for Vulcan and for user-configured hooks. */
public record BukkitEventAdapter(String id, String pluginName, String eventClass, String playerPath,
                                 String checkPath, String vlPath, String detailPath, String reasonPath,
                                 java.util.List<String> cancelSignals) implements VerificationAdapter {

    public BukkitEventAdapter(String id, String pluginName, String eventClass, String playerPath,
                              String checkPath, String vlPath, String detailPath) {
        this(id, pluginName, eventClass, playerPath, checkPath, vlPath, detailPath, "", java.util.List.of());
    }

    @Override
    public boolean appliesTo(Plugin target) { return target.getName().equalsIgnoreCase(pluginName); }

    @Override
    public AutoCloseable attach(Plugin owner, Plugin target, FlagSink sink) throws ReflectiveOperationException {
        Class<? extends Event> type = Class.forName(eventClass, true, target.getClass().getClassLoader())
                .asSubclass(Event.class);
        Listener listener = new Listener() {};
        boolean[] warned = new boolean[1];
        Bukkit.getPluginManager().registerEvent(type, listener, EventPriority.MONITOR, (ignored, event) -> {
            if (!type.isInstance(event)) return;
            try {
                deliver(event, sink);
            } catch (RuntimeException e) {
                if (!warned[0]) {
                    warned[0] = true;
                    owner.getLogger().log(Level.WARNING, "Hook " + id + " failed (reported once)", e);
                }
            }
        }, owner, false);
        return () -> HandlerList.unregisterAll(listener);
    }

    private void deliver(Event event, FlagSink sink) {
        Object player = Reflect.path(event, playerPath);
        UUID uuid = null;
        String name = null;
        if (player instanceof OfflinePlayer offline) {
            uuid = offline.getUniqueId();
            name = offline.getName();
        } else if (player instanceof UUID value) {
            uuid = value;
        } else if (Reflect.path(player, "getUniqueId") instanceof UUID value) {
            uuid = value;
            name = Reflect.text(Reflect.path(player, "getName"));
        }
        if (uuid == null) throw new IllegalStateException("'" + playerPath + "' did not return a player");
        String detail = Reflect.text(Reflect.path(event, detailPath));
        String reason = Reflect.text(Reflect.path(event, reasonPath));
        if (!reason.isEmpty()) detail = detail.isEmpty() ? reason : detail + " | " + reason;
        boolean cancelled = event instanceof Cancellable c && c.isCancelled();
        // getters the plugin uses to say "I blocked this", for events that are not Cancellable
        for (String signal : cancelSignals) cancelled |= Boolean.TRUE.equals(Reflect.path(event, signal));
        sink.flag(uuid, name, Reflect.text(Reflect.path(event, checkPath)), Reflect.number(Reflect.path(event, vlPath)),
                detail, id, cancelled);
    }
}
