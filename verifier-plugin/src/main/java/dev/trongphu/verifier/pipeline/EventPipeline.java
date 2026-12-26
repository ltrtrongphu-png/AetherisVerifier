package dev.trongphu.verifier.pipeline;

import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.storage.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Ring buffers sharded by player (producers for different players do not contend) drained by one
 * writer thread, which batches by size and flushes at least every idle period.
 */
public final class EventPipeline implements AutoCloseable {
    /** How the writer waits when idle. Busy spinning is deliberately not offered. */
    public enum WaitStrategy {
        SLEEPING, YIELDING, BLOCKING;

        public static WaitStrategy parse(String name) {
            for (WaitStrategy w : values()) if (w.name().equalsIgnoreCase(name)) return w;
            return null;
        }
    }

    private static final int YIELDS = 64;

    private final RingBuffer<Entry>[] shards;
    private final AtomicLongArray offered;
    private final AtomicLongArray written;
    private final Repository repository;
    private final Logger logger;
    private final int batchSize;
    private final WaitStrategy wait;
    private final Thread consumer;
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong coalesced = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean running = true;
    private volatile boolean parked;
    // Per-session losses: a session that lost data must never be reported as PASS.
    private final ConcurrentHashMap<String, LongAdder> droppedBySession = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> failedBySession = new ConcurrentHashMap<>();

    public EventPipeline(Repository repository, Logger logger, int capacity, int batchSize) {
        this(repository, logger, capacity, batchSize, 1, WaitStrategy.SLEEPING);
    }

    /** capacity is the total over all shards. */
    @SuppressWarnings("unchecked")
    public EventPipeline(Repository repository, Logger logger, int capacity, int batchSize, int shardCount,
                         WaitStrategy wait) {
        this.repository = repository;
        this.logger = logger;
        int count = Integer.highestOneBit(Math.max(1, Math.min(shardCount, 64)));
        this.shards = new RingBuffer[count];
        for (int i = 0; i < count; i++) shards[i] = new RingBuffer<>(Math.max(2, capacity / count));
        this.offered = new AtomicLongArray(count);
        this.written = new AtomicLongArray(count);
        this.batchSize = Math.max(1, batchSize);
        this.wait = wait;
        this.consumer = new Thread(this::run, "PluginVerifier-writer");
        this.consumer.setDaemon(true);
        this.consumer.start();
    }

    private static String key(Entry entry) {
        return switch (entry) {
            case Entry.Evidence e -> e.playerId();
            case Entry.Action a -> a.playerId();
            case Entry.Trial t -> t.playerId();
            case Entry.Reaction r -> r.playerId();
            default -> "";
        };
    }

    /** Hot path: no lock, no I/O. */
    public void publish(Entry entry) {
        String key = key(entry);
        int shard = (key == null ? 0 : key.hashCode() ^ (key.hashCode() >>> 16)) & (shards.length - 1);
        if (running && shards[shard].offer(entry)) {
            offered.incrementAndGet(shard);
            accepted.incrementAndGet();
            if (wait == WaitStrategy.BLOCKING && parked) LockSupport.unpark(consumer);
        } else {
            dropped.incrementAndGet();
            droppedBySession.computeIfAbsent(entry.sessionId(), k -> new LongAdder()).increment();
        }
    }

    public long dropped(String sessionId) { return sum(droppedBySession.get(sessionId)); }

    public long failed(String sessionId) { return sum(failedBySession.get(sessionId)); }

    private static long sum(LongAdder n) { return n == null ? 0 : n.sum(); }

    private void run() {
        List<Entry> batch = new ArrayList<>(batchSize);
        long[] taken = new long[shards.length];
        int idle = 0;
        while (running || pending() > 0) {
            boolean any = true;
            while (batch.size() < batchSize && any) {
                any = false;
                for (int i = 0; i < shards.length && batch.size() < batchSize; i++) {
                    Entry next = shards[i].poll();
                    if (next == null) continue;
                    batch.add(next);
                    taken[i]++;
                    any = true;
                }
            }
            if (batch.isEmpty()) {
                if (wait == WaitStrategy.YIELDING && idle++ < YIELDS) Thread.yield();
                else if (wait == WaitStrategy.BLOCKING) {
                    parked = true;
                    // the timeout covers the race between the emptiness check and the producer's unpark
                    if (pending() == 0 && running) LockSupport.parkNanos(500_000_000L);
                    parked = false;
                } else LockSupport.parkNanos(20_000_000L);
                continue;
            }
            idle = 0;
            write(batch);
            for (int i = 0; i < shards.length; i++) {
                written.addAndGet(i, taken[i]);
                taken[i] = 0;
            }
            batch.clear();
        }
    }

    private void write(List<Entry> batch) {
        // A listener that throws on every move floods identical rows; one per batch keeps the evidence.
        List<Entry> out = new ArrayList<>(batch.size());
        java.util.Set<String> failures = new java.util.HashSet<>();
        for (Entry e : batch) {
            if (e instanceof Entry.Failure f && !failures.add(f.sessionId() + '|' + f.listener() + '|' + f.error())) {
                coalesced.incrementAndGet();
            } else out.add(e);
        }
        try {
            repository.write(out);
        } catch (Exception e) {
            failed.addAndGet(out.size());
            for (Entry entry : out) {
                failedBySession.computeIfAbsent(entry.sessionId(), k -> new LongAdder()).increment();
            }
            logger.log(Level.SEVERE, String.format(Locale.ROOT, "Could not write %d entries", out.size()), e);
        }
    }

    /** Waits until everything published before this call is written. Never call on a tick thread. */
    public boolean flush(long timeoutMillis) {
        long[] target = new long[shards.length];
        for (int i = 0; i < shards.length; i++) target[i] = offered.get(i);
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        for (int i = 0; i < shards.length; i++) {
            while (written.get(i) < target[i]) {
                if (System.nanoTime() > deadline || !consumer.isAlive()) return false;
                LockSupport.unpark(consumer);
                LockSupport.parkNanos(1_000_000L);
            }
        }
        return true;
    }

    /** Current queue depth over all shards. */
    public int pending() {
        int n = 0;
        for (RingBuffer<Entry> r : shards) n += r.size();
        return n;
    }

    public int capacity() { return shards.length * shards[0].capacity(); }
    public int shards() { return shards.length; }
    public long accepted() { return accepted.get(); }
    public long dropped() { return dropped.get(); }
    public long coalesced() { return coalesced.get(); }
    public long failed() { return failed.get(); }

    @Override
    public void close() {
        running = false;
        LockSupport.unpark(consumer);
        try {
            consumer.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (consumer.isAlive()) logger.warning("Writer thread did not finish; " + pending() + " entries pending");
    }
}
