package dev.trongphu.verifier.perf;

import dev.trongphu.verifier.model.ListenerStats;
import dev.trongphu.verifier.storage.Repository.PerfSample;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns cumulative histograms into per-interval percentiles. Runs off the hot path; the measured
 * listeners allocate nothing extra. Not thread safe: one sampler per session, one caller.
 */
public final class PerfSampler {
    private final Map<ListenerStats, long[]> previous = new IdentityHashMap<>();

    public List<PerfSample> sample(Iterable<ListenerStats> stats, long now) {
        List<PerfSample> out = new ArrayList<>();
        for (ListenerStats s : stats) {
            long[] current = new long[256];
            s.copyBuckets(current);
            long[] old = previous.put(s, current);
            long[] delta = new long[256];
            long calls = 0;
            for (int i = 0; i < 256; i++) {
                delta[i] = current[i] - (old == null ? 0 : old[i]);
                calls += delta[i];
            }
            if (calls == 0) continue;
            long cap = s.maxSoFar();
            out.add(new PerfSample(now, s.listener(), s.event(), calls, ListenerStats.percentile(delta, 0.50, cap),
                    ListenerStats.percentile(delta, 0.95, cap), ListenerStats.percentile(delta, 0.99, cap)));
        }
        return out;
    }

    /** Intervals whose p99 is at least factor times the listener's median p99 and above floorNanos. */
    public static List<PerfSample> spikes(List<PerfSample> samples, double factor, long floorNanos) {
        Map<String, List<Long>> byListener = new java.util.HashMap<>();
        for (PerfSample s : samples) {
            byListener.computeIfAbsent(s.listener() + "|" + s.event(), k -> new ArrayList<>()).add(s.p99());
        }
        byListener.values().forEach(java.util.Collections::sort);
        return samples.stream().filter(s -> {
            List<Long> all = byListener.get(s.listener() + "|" + s.event());
            long median = all.get((all.size() - 1) / 2);
            return all.size() >= 3 && s.p99() >= floorNanos && s.p99() >= median * factor;
        }).toList();
    }
}
