package dev.trongphu.verifier;

import dev.trongphu.verifier.hook.ListenerHooks;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ListenerHooksTest {
    static final class DemoEvent extends Event {
        static final HandlerList HANDLERS = new HandlerList();
        @Override public HandlerList getHandlers() { return HANDLERS; }
    }

    private static Plugin plugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "isEnabled" -> true;
                    default -> null;
                });
    }

    @Test
    void wrapKeepsOrderAndUnwrapRestoresOriginals() throws Exception {
        Plugin target = plugin();
        Plugin other = plugin();
        List<String> calls = new ArrayList<>();
        RegisteredListener a = listener(calls, "a", other);
        RegisteredListener b = listener(calls, "b", target);
        RegisteredListener c = listener(calls, "c", other);
        HandlerList list = DemoEvent.HANDLERS;
        list.register(a);
        list.register(b);
        list.register(c);
        ListenerHooks hooks = new ListenerHooks(target, (l, t) -> {});

        hooks.wrap();
        hooks.wrap(); // idempotent
        assertEquals(3, list.getRegisteredListeners().length);
        assertNotSame(b, list.getRegisteredListeners()[1]);
        for (RegisteredListener each : list.getRegisteredListeners()) each.callEvent(new DemoEvent());
        assertEquals(List.of("a", "b", "c"), calls);
        assertEquals(1, hooks.snapshots().getFirst().calls());

        hooks.unwrap();
        assertArrayEquals(new RegisteredListener[]{a, b, c}, list.getRegisteredListeners());
    }

    private static RegisteredListener listener(List<String> calls, String name, Plugin owner) {
        return new RegisteredListener(new Listener() {}, (l, e) -> calls.add(name), EventPriority.NORMAL, owner, false);
    }
}
