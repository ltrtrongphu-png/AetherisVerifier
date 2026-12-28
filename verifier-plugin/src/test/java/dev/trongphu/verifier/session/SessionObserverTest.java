package dev.trongphu.verifier.session;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SessionObserverTest {
    static final class DemoEvent extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;
        @Override public HandlerList getHandlers() { return HANDLERS; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean value) { cancelled = value; }
    }

    private static Plugin plugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "getName" -> "Target";
                    case "getLogger" -> Logger.getLogger("target");
                    default -> null;
                });
    }

    @Test
    void cancellationEvidenceIsScopedToBlockCoordinates() {
        Session session = new Session("s1", plugin());
        session.recordCancellation("BlockBreakEvent", new org.bukkit.Location(null, 10.2, 64, -4.8));
        assertEquals(1, session.cancelledEvents("BlockBreakEvent", new org.bukkit.Location(null, 10, 64, -5)));
        assertEquals(0, session.cancelledEvents("BlockBreakEvent", new org.bukkit.Location(null, 11, 64, -5)));
    }

    @Test
    void onlyNewTargetHandlerCancellationTransitionsAreCounted() {
        Session session = new Session("s1", plugin());
        SessionObserver observer = new SessionObserver(null, session);
        DemoEvent event = new DemoEvent();

        observer.after(null, event, null, 10, false, true);
        assertEquals(1, session.cancelledEvents("DemoEvent"));

        observer.after(null, event, null, 10, true, true);
        assertEquals(1, session.cancelledEvents("DemoEvent"));

        observer.after(null, event, null, 10, false, false);
        assertEquals(1, session.cancelledEvents("DemoEvent"));
    }
}
