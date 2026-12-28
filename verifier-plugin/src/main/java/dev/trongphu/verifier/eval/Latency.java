package dev.trongphu.verifier.eval;

import dev.trongphu.verifier.model.Entry.Reaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Detection latency per reaction type. Only reactions measured from a stimulus count. */
public record Latency(String type, int count, int measured, long p50Millis, long p95Millis, long p50Ticks,
                      long p95Ticks) {

    public static List<Latency> of(List<Reaction> reactions) {
        Map<String, List<Reaction>> byType = new TreeMap<>();
        for (Reaction r : reactions) {
            // Only a reaction inside the target handler or explicitly reported by its API is attributable.
            if (!"causal".equals(r.attribution()) && !"reported".equals(r.attribution())) continue;
            byType.computeIfAbsent(r.type(), k -> new ArrayList<>()).add(r);
        }
        List<Latency> out = new ArrayList<>();
        byType.forEach((type, list) -> {
            long[] ms = list.stream().mapToLong(Reaction::latencyMillis).filter(v -> v >= 0).sorted().toArray();
            long[] ticks = list.stream().mapToLong(Reaction::latencyTicks).filter(v -> v >= 0).sorted().toArray();
            out.add(new Latency(type, list.size(), ms.length, rank(ms, 0.5), rank(ms, 0.95), rank(ticks, 0.5),
                    rank(ticks, 0.95)));
        });
        return out;
    }

    /** Nearest-rank percentile; -1 without data. */
    static long rank(long[] sorted, double fraction) {
        if (sorted.length == 0) return -1;
        return sorted[Math.max(0, (int) Math.ceil(sorted.length * fraction) - 1)];
    }
}
