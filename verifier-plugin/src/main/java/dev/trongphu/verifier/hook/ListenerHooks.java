package dev.trongphu.verifier.hook;

import dev.trongphu.verifier.model.ListenerStats;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

/**
 * Swaps the target's RegisteredListeners for timing proxies, keeping the order inside each priority.
 * wrap/unwrap must run on the global region thread (or in onDisable).
 */
public final class ListenerHooks {
    private final Plugin target;
    private final BiConsumer<TimedListener, Throwable> onFailure;
    private final ConcurrentLinkedQueue<ListenerStats> stats = new ConcurrentLinkedQueue<>();

    /** Sees every call into the target. Implementations must be cheap and must not throw. */
    public interface Observer {
        /** Called before the target's handler; the result is handed back to {@link #after}. */
        Object before(TimedListener listener, Event event);

        void after(TimedListener listener, Event event, Object token, long nanos, boolean wasCancelled,
                   boolean isCancelled);
    }

    private static final ThreadLocal<ListenerHooks> CURRENT = new ThreadLocal<>();
    private volatile Observer observer;

    /** The hooks whose target listener is running on this thread, or null. This is what makes a reaction causal. */
    public static ListenerHooks current() { return CURRENT.get(); }

    public void observer(Observer observer) { this.observer = observer; }

    /** Number of this instance's proxies still registered; 0 after a complete unwrap. */
    public int installed() {
        int n = 0;
        for (HandlerList list : HandlerList.getHandlerLists()) {
            for (RegisteredListener l : list.getRegisteredListeners()) {
                if (l instanceof TimedListener timed && timed.hooks() == this) n++;
            }
        }
        return n;
    }

    public ListenerHooks(Plugin target, BiConsumer<TimedListener, Throwable> onFailure) {
        this.target = target;
        this.onFailure = onFailure;
    }

    /** Safe to call repeatedly; picks up listeners the target registered after connecting. */
    public void wrap() {
        for (HandlerList list : HandlerList.getHandlerLists()) {
            swap(list, current -> current.getPlugin() == target && !(current instanceof TimedListener)
                    ? proxy(current) : current);
        }
    }

    public void unwrap() {
        for (HandlerList list : HandlerList.getHandlerLists()) {
            // Only proxies still registered are restored, so listeners the target removed stay removed.
            swap(list, current -> current instanceof TimedListener timed && timed.hooks() == this
                    ? timed.original : current);
        }
    }

    private TimedListener proxy(RegisteredListener original) {
        return new TimedListener(this, original);
    }

    /**
     * register, unregister and bake are synchronized on the HandlerList, so holding its monitor makes
     * an event thread that needs a re-bake wait until the swap is complete.
     */
    private static void swap(HandlerList list, UnaryOperator<RegisteredListener> replace) {
        synchronized (list) {
            RegisteredListener[] all = list.getRegisteredListeners();
            int start = 0;
            while (start < all.length) {
                int end = start;
                while (end < all.length && all[end].getPriority() == all[start].getPriority()) end++;
                List<RegisteredListener> replaced = new ArrayList<>();
                int first = -1;
                for (int i = start; i < end; i++) {
                    RegisteredListener next = replace.apply(all[i]);
                    if (next != all[i] && first < 0) first = i;
                    if (first >= 0) replaced.add(next);
                }
                if (first >= 0) {
                    for (int i = first; i < end; i++) list.unregister(all[i]);
                    for (RegisteredListener listener : replaced) list.register(listener);
                }
                start = end;
            }
            list.bake();
        }
    }

    public List<ListenerStats.Snapshot> snapshots() {
        return stats.stream().map(ListenerStats::snapshot).filter(s -> s.calls() > 0 || s.errors() > 0).toList();
    }

    /** Live statistics objects, for the interval sampler. */
    public Iterable<ListenerStats> liveStats() { return stats; }

    public static final class TimedListener extends RegisteredListener {
        private final ListenerHooks owner;
        private final RegisteredListener original;
        private final java.util.concurrent.ConcurrentHashMap<Class<?>, ListenerStats> byEvent = new java.util.concurrent.ConcurrentHashMap<>();

        private TimedListener(ListenerHooks owner, RegisteredListener original) {
            super(original.getListener(), (listener, event) -> {}, original.getPriority(),
                    original.getPlugin(), original.isIgnoringCancelled());
            this.owner = owner;
            this.original = original;
        }

        private ListenerHooks hooks() { return owner; }

        public String name() { return original.getListener().getClass().getName(); }

        @Override
        public void callEvent(Event event) throws EventException {
            boolean before = event instanceof Cancellable c && c.isCancelled();
            if (before && original.isIgnoringCancelled()) return;
            Observer watch = owner.observer;
            Object token = null;
            if (watch != null) {
                try {
                    token = watch.before(this, event);
                } catch (RuntimeException e) {
                    watch = null; // observation must never break the target
                }
            }
            ListenerHooks outer = CURRENT.get();
            CURRENT.set(owner);
            long start = System.nanoTime();
            try {
                original.callEvent(event);
            } catch (EventException | RuntimeException | Error failure) {
                statsFor(event).error();
                owner.onFailure.accept(this, failure);
                throw failure;
            } finally {
                long nanos = System.nanoTime() - start;
                if (outer == null) CURRENT.remove(); else CURRENT.set(outer);
                boolean after = event instanceof Cancellable c && c.isCancelled();
                statsFor(event).record(nanos, before, after);
                if (watch != null) {
                    try {
                        watch.after(this, event, token, nanos, before, after);
                    } catch (RuntimeException e) {
                        java.util.logging.Logger.getLogger("PluginVerifier").warning("Observer: " + e);
                    }
                }
            }
        }

        private ListenerStats statsFor(Event event) {
            ListenerStats found = byEvent.get(event.getClass());
            if (found != null) return found;
            return byEvent.computeIfAbsent(event.getClass(), type -> {
                ListenerStats created = new ListenerStats(name(), type.getSimpleName(),
                        original.getPriority().name(), original.isIgnoringCancelled());
                owner.stats.add(created);
                return created;
            });
        }
    }
}
