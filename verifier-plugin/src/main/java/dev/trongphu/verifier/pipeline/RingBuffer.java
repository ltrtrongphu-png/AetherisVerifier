package dev.trongphu.verifier.pipeline;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Bounded lock-free multi-producer / single-consumer ring buffer (Vyukov sequence scheme). */
public final class RingBuffer<E> {
    private final int mask;
    private final AtomicReferenceArray<E> slots;
    private final AtomicLongArray sequences;
    private final AtomicLong head = new AtomicLong();
    private volatile long tail;

    public RingBuffer(int requestedCapacity) {
        int capacity = Integer.highestOneBit(Math.max(2, Math.min(requestedCapacity, 1 << 20)) - 1) << 1;
        mask = capacity - 1;
        slots = new AtomicReferenceArray<>(capacity);
        sequences = new AtomicLongArray(capacity);
        for (int i = 0; i < capacity; i++) sequences.set(i, i);
    }

    /** Never blocks. Returns false when the buffer is full. */
    public boolean offer(E value) {
        long pos = head.get();
        while (true) {
            int index = (int) pos & mask;
            long diff = sequences.get(index) - pos;
            if (diff == 0) {
                if (head.compareAndSet(pos, pos + 1)) {
                    slots.set(index, value);
                    sequences.set(index, pos + 1);
                    return true;
                }
                pos = head.get();
            } else if (diff < 0) {
                return false;
            } else {
                pos = head.get();
            }
        }
    }

    /** Single consumer thread only. */
    public E poll() {
        long pos = tail;
        int index = (int) pos & mask;
        if (sequences.get(index) != pos + 1) return null;
        E value = slots.get(index);
        slots.set(index, null);
        sequences.set(index, pos + mask + 1);
        tail = pos + 1;
        return value;
    }

    public int size() { return (int) Math.max(0, head.get() - tail); }
    public int capacity() { return mask + 1; }
}
