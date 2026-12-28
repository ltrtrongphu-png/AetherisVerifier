package dev.trongphu.verifier.session;

import dev.trongphu.verifier.errors.ErrorCollector;
import dev.trongphu.verifier.hook.ListenerHooks;
import dev.trongphu.verifier.model.ListenerStats;
import dev.trongphu.verifier.perf.PerfSampler;
import dev.trongphu.verifier.probe.ReactionTracker;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

public final class Session {
    final String id;
    final Plugin target;
    final long started = System.currentTimeMillis();
    final LongAdder flags = new LongAdder();
    final List<AutoCloseable> handles = new ArrayList<>();
    final List<String> adapterIds = new ArrayList<>();
    final ErrorCollector errors = new ErrorCollector();
    final PerfSampler sampler = new PerfSampler();
    final Map<String, ListenerStats> checkTimings = new ConcurrentHashMap<>();
    final Map<UUID, Long> lastFlag = new ConcurrentHashMap<>();
    /** Set on the first action reported through the API; guessing stops from then on. */
    volatile boolean reportsActions;
    volatile boolean usesApi;
    final ReactionTracker tracker = new ReactionTracker();
    final ListenerStats handlerTotal = new ListenerStats("*", "*", "*", false);
    final java.util.Set<String> leaks = ConcurrentHashMap.newKeySet();
    final Map<String, LongAdder> cancelledEvents = new ConcurrentHashMap<>();
    final Map<String, LongAdder> cancelledEventLocations = new ConcurrentHashMap<>();
    /** Capability keys that are switched on; forced by --profile or detected by the scan. */
    volatile List<String> profiles = List.of();
    volatile String forcedProfile;
    double baselineMspt = -1;
    double msptSum;
    long msptSamples;
    ListenerHooks hooks;
    boolean finished;

    Session(String id, Plugin target) {
        this.id = id;
        this.target = target;
    }

    public String id() { return id; }
    public String plugin() { return target.getName(); }
    public Plugin target() { return target; }
    public long started() { return started; }
    public long flags() { return flags.sum(); }
    public List<String> profiles() { return profiles; }
    public long handlerPercentile(double p) {
        var snap = handlerTotal.snapshot();
        return p < 0.9 ? snap.p50Nanos() : p < 0.97 ? snap.p95Nanos() : snap.p99Nanos();
    }
    public ErrorCollector errors() { return errors; }
    void recordCancellation(String event, org.bukkit.Location location) {
        cancelledEvents.computeIfAbsent(event, k -> new LongAdder()).increment();
        if (location != null) {
            String key = cancellationKey(event, location);
            // A busy server can produce unbounded distinct block coordinates; overflow only loses proof (INSUFFICIENT).
            synchronized (cancelledEventLocations) {
                if (cancelledEventLocations.containsKey(key) || cancelledEventLocations.size() < 512) {
                    cancelledEventLocations.computeIfAbsent(key, k -> new LongAdder()).increment();
                }
            }
        }
    }
    private static String cancellationKey(String event, org.bukkit.Location location) {
        String world = location.getWorld() == null ? "" : location.getWorld().getUID().toString();
        return event + "|" + world + "|" + location.getBlockX() + "," + location.getBlockY() + "," + location.getBlockZ();
    }
    public long cancelledEvents(String event) {
        LongAdder count = cancelledEvents.get(event);
        return count == null ? 0 : count.sum();
    }
    public long cancelledEvents(String event, org.bukkit.Location location) {
        if (location == null) return 0;
        LongAdder count = cancelledEventLocations.get(cancellationKey(event, location));
        return count == null ? 0 : count.sum();
    }
    public String adapters() {
        List<String> all = new ArrayList<>(adapterIds);
        if (usesApi) all.add("api");
        return all.isEmpty() ? "-" : String.join(", ", all);
    }
}
