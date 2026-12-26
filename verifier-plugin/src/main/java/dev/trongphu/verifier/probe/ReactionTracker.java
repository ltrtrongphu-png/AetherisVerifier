package dev.trongphu.verifier.probe;

import dev.trongphu.verifier.api.v3.ReactionType;

import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detection latency. A stimulus is the moment a labelled or injected behaviour starts for a player;
 * only the first reaction of each type after it is kept.
 */
public final class ReactionTracker {
    /** latencyMillis and latencyTicks are -1 when nothing was being measured. */
    public record Measured(String stimulus, long latencyMillis, long latencyTicks) {}

    private static final class Stimulus {
        final String name;
        final long time, tick;
        final EnumSet<ReactionType> seen = EnumSet.noneOf(ReactionType.class);

        Stimulus(String name, long time, long tick) {
            this.name = name;
            this.time = time;
            this.tick = tick;
        }
    }

    private final Map<UUID, Stimulus> open = new ConcurrentHashMap<>();

    /** Keeps the earliest stimulus until {@link #close}. */
    public void stimulate(UUID player, String name, long time, long tick) {
        open.putIfAbsent(player, new Stimulus(name, time, tick));
    }

    public boolean pending(UUID player) { return open.containsKey(player); }

    public void close(UUID player) { open.remove(player); }

    public void clear() { open.clear(); }

    /** null when this type was already recorded for the open stimulus. */
    public Measured react(UUID player, ReactionType type, long time, long tick) {
        Stimulus s = open.get(player);
        if (s == null) return new Measured("", -1, -1);
        synchronized (s) {
            if (!s.seen.add(type)) return null;
        }
        return new Measured(s.name, Math.max(0, time - s.time), Math.max(0, tick - s.tick));
    }
}
