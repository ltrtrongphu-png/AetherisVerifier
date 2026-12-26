package dev.trongphu.verifier.model;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/** Allocation-free timing statistics for one wrapped listener (log-scale histogram, ~19% resolution). */
public final class ListenerStats {
    private final String listener;
    private final String event;
    private final String priority;
    private final boolean ignoreCancelled;
    private final LongAdder calls = new LongAdder();
    private final LongAdder totalNanos = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder cancelled = new LongAdder();
    private final LongAdder uncancelled = new LongAdder();
    private final AtomicLong maxNanos = new AtomicLong();
    private final AtomicLongArray buckets = new AtomicLongArray(256);

    public ListenerStats(String listener, String event, String priority, boolean ignoreCancelled) {
        this.listener = listener;
        this.event = event;
        this.priority = priority;
        this.ignoreCancelled = ignoreCancelled;
    }

    public void record(long nanos, boolean wasCancelled, boolean isCancelled) {
        long value = Math.max(1, nanos);
        calls.increment();
        totalNanos.add(value);
        buckets.incrementAndGet(bucket(value));
        if (value > maxNanos.get()) maxNanos.accumulateAndGet(value, Math::max);
        if (!wasCancelled && isCancelled) cancelled.increment();
        if (wasCancelled && !isCancelled) uncancelled.increment();
    }

    public void error() { errors.increment(); }

    static int bucket(long value) {
        int exp = 63 - Long.numberOfLeadingZeros(value);
        int sub = exp >= 2 ? (int) (value >>> (exp - 2)) & 3 : 0;
        return Math.min(255, exp * 4 + sub);
    }

    static long upperBound(int bucket) {
        int exp = bucket / 4;
        int sub = bucket % 4;
        return exp >= 2 ? ((4L + sub + 1) << (exp - 2)) - 1 : (2L << exp) - 1;
    }

    /** Percentile of a histogram (counts per bucket), capped at {@code cap}. */
    public static long percentile(long[] histogram, double fraction, long cap) {
        long total = 0;
        for (long n : histogram) total += n;
        if (total == 0) return 0;
        long rank = (long) Math.ceil(total * fraction);
        long seen = 0;
        for (int i = 0; i < histogram.length; i++) {
            seen += histogram[i];
            if (seen >= rank) return Math.min(upperBound(i), cap);
        }
        return cap;
    }

    /** Copies the cumulative histogram into {@code into} (length 256). Used by the interval sampler. */
    public void copyBuckets(long[] into) {
        for (int i = 0; i < 256; i++) into[i] = buckets.get(i);
    }

    public String listener() { return listener; }
    public String event() { return event; }
    public long maxSoFar() { return maxNanos.get(); }

    public Snapshot snapshot() {
        long count = calls.sum();
        long[] histogram = new long[256];
        copyBuckets(histogram);
        long max = maxNanos.get();
        return new Snapshot(listener, event, priority, ignoreCancelled, count,
                count == 0 ? 0 : totalNanos.sum() / count, percentile(histogram, 0.50, max),
                percentile(histogram, 0.95, max), percentile(histogram, 0.99, max), max, errors.sum(), cancelled.sum(), uncancelled.sum());
    }

    public record Snapshot(String listener, String event, String priority, boolean ignoreCancelled, long calls,
                           long avgNanos, long p50Nanos, long p95Nanos, long p99Nanos, long maxNanos, long errors,
                           long cancelled, long uncancelled) {}
}
