package dev.trongphu.verifier.context;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The last steps seen for each player: packet in, Bukkit event, plugin action, packet out. One sequence
 * number orders them across threads. Bounded per player, so it costs a fixed amount of memory.
 */
public final class CausalTrace {
    public static final int DEPTH = 48;

    /** kind: IN, EVENT, ACTION, OUT. */
    public record Node(long seq, long time, long tick, String kind, String type, String detail) {}

    private final AtomicLong sequence = new AtomicLong();
    private final Map<UUID, ArrayDeque<Node>> players = new ConcurrentHashMap<>();

    public void add(UUID player, long tick, String kind, String type, String detail) {
        if (player == null) return;
        ArrayDeque<Node> nodes = players.computeIfAbsent(player, k -> new ArrayDeque<>(DEPTH));
        Node node = new Node(sequence.incrementAndGet(), System.currentTimeMillis(), tick, kind, type, detail);
        synchronized (nodes) {
            if (nodes.size() >= DEPTH) nodes.pollFirst();
            nodes.addLast(node);
        }
    }

    public List<Node> tail(UUID player, int count) {
        ArrayDeque<Node> nodes = player == null ? null : players.get(player);
        if (nodes == null) return List.of();
        synchronized (nodes) {
            List<Node> all = new ArrayList<>(nodes);
            return all.subList(Math.max(0, all.size() - count), all.size());
        }
    }

    public void forget(UUID player) { players.remove(player); }

    public void clear() { players.clear(); }
}
