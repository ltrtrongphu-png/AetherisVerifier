package dev.trongphu.verifier.probe;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Server-side view of the hits between probe bots while the combat probe runs. */
public final class CombatMonitor implements Listener {
    /** Vanilla ignores equal or weaker hits for 10 ticks after one lands. */
    private static final long INVULNERABILITY_MILLIS = 450;

    private final Plugin owner;
    private final Set<UUID> bots;
    private final Map<UUID, long[]> lastHit = new ConcurrentHashMap<>();
    private final Map<UUID, Double> lastDamage = new ConcurrentHashMap<>();
    public final LongAdder hits = new LongAdder();
    public final LongAdder cancelled = new LongAdder();
    public final LongAdder tooFast = new LongAdder();
    public final LongAdder cancelledButDamaged = new LongAdder();
    public final LongAdder velocities = new LongAdder();
    private volatile double maxVelocity;

    public CombatMonitor(Plugin owner, Set<UUID> bots) {
        this.owner = owner;
        this.bots = bots;
    }

    public double maxVelocity() { return maxVelocity; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !bots.contains(victim.getUniqueId())) return;
        if (event.isCancelled()) {
            cancelled.increment();
            double health = victim.getHealth();
            victim.getScheduler().execute(owner, () -> {
                if (victim.getHealth() < health - 0.01) cancelledButDamaged.increment();
            }, null, 1L);
            return;
        }
        hits.increment();
        long now = System.currentTimeMillis();
        long[] last = lastHit.computeIfAbsent(victim.getUniqueId(), k -> new long[1]);
        double damage = event.getDamage();
        if (now - last[0] < INVULNERABILITY_MILLIS
                && damage <= lastDamage.getOrDefault(victim.getUniqueId(), 0.0) + 1e-6) tooFast.increment();
        last[0] = now;
        lastDamage.put(victim.getUniqueId(), damage);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        if (!bots.contains(event.getPlayer().getUniqueId())) return;
        velocities.increment();
        maxVelocity = Math.max(maxVelocity, event.getVelocity().length());
    }
}
