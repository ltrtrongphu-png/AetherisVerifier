package dev.trongphu.verifier.context;

import dev.trongphu.verifier.sched.Schedulers;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Caches player state on the thread that owns each player, so flags raised on netty or async
 * threads can read context without touching Bukkit objects.
 */
public final class ContextTracker {
    private static final long PERIOD = 5L;

    public record Snapshot(String name, int ping, double regionTps, String state) {}

    private final Plugin plugin;
    private final Schedulers schedulers;
    private final boolean usePacketEvents;
    private final ConcurrentHashMap<UUID, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> tasks = new ConcurrentHashMap<>();
    private final CausalTrace trace = new CausalTrace();
    private ScheduledTask tickTask;
    private volatile PacketRates packets;
    private volatile long tick;
    private volatile double tps = 20;
    private volatile double mspt = -1;
    private long sampleStart;
    private volatile boolean running;

    public ContextTracker(Plugin plugin, Schedulers schedulers, boolean usePacketEvents) {
        this.plugin = plugin;
        this.schedulers = schedulers;
        this.usePacketEvents = usePacketEvents;
    }

    /** Global region thread. */
    public void start() {
        if (running) return;
        running = true;
        sampleStart = System.nanoTime();
        tickTask = schedulers.globalRepeating(this::onTick, 1L);
        if (usePacketEvents && Bukkit.getPluginManager().isPluginEnabled("packetevents")) {
            try {
                packets = new PacketObserver(trace, this::tick);
            } catch (LinkageError | RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "PacketEvents hook unavailable", e);
            }
        }
        Bukkit.getOnlinePlayers().forEach(this::track);
    }

    public void stop() {
        if (!running) return;
        running = false;
        if (tickTask != null) tickTask.cancel();
        tasks.values().forEach(ScheduledTask::cancel);
        tasks.clear();
        snapshots.clear();
        trace.clear();
        if (packets != null) packets.close();
        packets = null;
    }

    private void onTick() {
        if (++tick % 20 != 0) return;
        long now = System.nanoTime();
        tps = Math.min(20.0, 20e9 / Math.max(1, now - sampleStart));
        sampleStart = now;
        if (schedulers.folia()) return; // there is no single server MSPT on Folia
        mspt = Bukkit.getAverageTickTime();
    }

    public void track(Player player) {
        if (!running) return;
        UUID id = player.getUniqueId();
        long[] last = {System.nanoTime()};
        double[] regionTps = {20};
        ScheduledTask task = schedulers.entityRepeating(player, () -> {
            long now = System.nanoTime();
            double sample = Math.min(20.0, PERIOD * 1e9 / Math.max(1, now - last[0]));
            regionTps[0] = regionTps[0] * 0.5 + sample * 0.5;
            last[0] = now;
            snapshots.put(id, capture(player, regionTps[0]));
        }, PERIOD);
        if (task != null) {
            ScheduledTask old = tasks.put(id, task);
            if (old != null) old.cancel();
        }
    }

    public void forget(UUID id) {
        ScheduledTask task = tasks.remove(id);
        if (task != null) task.cancel();
        snapshots.remove(id);
        trace.forget(id);
        if (packets != null) packets.forget(id);
    }

    private static Snapshot capture(Player player, double regionTps) {
        Location at = player.getLocation();
        Entity vehicle = player.getVehicle();
        String effects = player.getActivePotionEffects().stream()
                .map((PotionEffect e) -> e.getType().getKey().getKey() + ":" + (e.getAmplifier() + 1))
                .collect(Collectors.joining(","));
        String state = "gm=" + player.getGameMode()
                + " world=" + at.getWorld().getName()
                + " pos=" + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ()
                + " below=" + at.getBlock().getRelative(BlockFace.DOWN).getType()
                + " vehicle=" + (vehicle == null ? "none" : vehicle.getType())
                + " gliding=" + player.isGliding()
                + " flying=" + player.isFlying()
                + " liquid=" + (player.isInWater() || player.isInLava())
                + " effects=[" + effects + "]"
                + " protocol=" + player.getProtocolVersion()
                + " client=" + player.getClientBrandName()
                + " server=" + Bukkit.getMinecraftVersion();
        return new Snapshot(player.getName(), player.getPing(), regionTps, state);
    }

    public Snapshot snapshot(UUID id) { return snapshots.get(id); }

    public String packetInfo(UUID id) {
        PacketRates rates = packets;
        return rates == null ? "" : rates.describe(id);
    }

    public CausalTrace trace() { return trace; }
    public boolean packetsHooked() { return packets != null; }
    public long tick() { return tick; }
    public double tps() { return tps; }
    public double mspt() { return mspt; }
}
