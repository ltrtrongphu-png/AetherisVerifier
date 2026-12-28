package dev.trongphu.verifier.session;

import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.hook.ListenerHooks;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryInteractEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.inventory.ItemStack;

/**
 * Runs around every call into the target: causal trace, total handler histogram, cancel reactions, and
 * detection of handlers that cancel an event yet still change the player.
 */
final class SessionObserver implements ListenerHooks.Observer {
    /** items is -1 when the inventory is not part of the check. */
    private record Before(double health, int items, double x, double y, double z) {}

    private final SessionManager manager;
    private final Session session;

    SessionObserver(SessionManager manager, Session session) {
        this.manager = manager;
        this.session = session;
    }

    /** The player who acted, which for damage is the attacker. */
    static Player actor(Event event) {
        if (event instanceof EntityDamageByEntityEvent d && d.getDamager() instanceof Player p) return p;
        if (event instanceof PlayerEvent e) return e.getPlayer();
        if (event instanceof BlockBreakEvent e) return e.getPlayer();
        if (event instanceof BlockPlaceEvent e) return e.getPlayer();
        if (event instanceof InventoryInteractEvent e) return e.getWhoClicked() instanceof Player p ? p : null;
        if (event instanceof EntityEvent e) return e.getEntity() instanceof Player p ? p : null;
        return null;
    }

    private static Location location(Event event) {
        if (event instanceof BlockBreakEvent e) return e.getBlock().getLocation();
        if (event instanceof BlockPlaceEvent e) return e.getBlockPlaced().getLocation();
        if (event instanceof PlayerBucketEmptyEvent e) return e.getBlock().getLocation();
        if (event instanceof EntityExplodeEvent e) return e.getLocation();
        return null;
    }

    @Override
    public Object before(ListenerHooks.TimedListener listener, Event event) {
        if (!manager.settings().probes().stateLeak() || !(event instanceof Cancellable)
                || event.isAsynchronous() || event instanceof PlayerMoveEvent) return null;
        Player player = actor(event);
        return player == null ? null : capture(player, event);
    }

    private static Before capture(Player player, Event event) {
        boolean inventory = event instanceof InventoryInteractEvent || event instanceof PlayerInteractEvent
                || event instanceof PlayerDropItemEvent || event instanceof BlockPlaceEvent;
        int items = -1;
        if (inventory) {
            items = 0;
            for (ItemStack item : player.getInventory().getContents()) if (item != null) items += item.getAmount();
        }
        var at = player.getLocation();
        return new Before(player.getHealth(), items, at.getX(), at.getY(), at.getZ());
    }

    @Override
    public void after(ListenerHooks.TimedListener listener, Event event, Object token, long nanos,
                      boolean wasCancelled, boolean isCancelled) {
        session.handlerTotal.record(nanos, wasCancelled, isCancelled);
        if (!wasCancelled && isCancelled) session.recordCancellation(event.getEventName(), location(event));
        Player player = actor(event);
        if (player == null) return;
        boolean pending = session.tracker.pending(player.getUniqueId());
        String name = event.getEventName();
        // movement fires for every player on every tick: only trace it while something is being measured
        if (pending || !(event instanceof PlayerMoveEvent)) {
            manager.context().trace().add(player.getUniqueId(), manager.context().tick(), "EVENT", name,
                    listener.name() + " " + nanos / 1000 + "µs" + (!wasCancelled && isCancelled ? " CANCEL" : ""));
        }
        if (!wasCancelled && isCancelled && pending) {
            manager.reaction(session, player.getUniqueId(), player.getName(), ReactionType.CANCEL_EVENT, "causal", name);
        }
        if (isCancelled && token instanceof Before before) {
            Before now = capture(player, event);
            String change = "";
            if (now.health() < before.health() - 0.01) change = "máu " + before.health() + " -> " + now.health();
            else if (before.items() >= 0 && now.items() != before.items()) {
                change = "số vật phẩm " + before.items() + " -> " + now.items();
            } else if ((now.x() != before.x() || now.y() != before.y()
                    || now.z() != before.z())) change = "vị trí đổi";
            if (!change.isEmpty() && session.leaks.add(listener.name() + "|" + name)) {
                manager.finding(session, "state-leak", "WARN", listener.name() + " huỷ " + name + " nhưng vẫn đổi trạng thái",
                        change);
            }
        }
    }
}
