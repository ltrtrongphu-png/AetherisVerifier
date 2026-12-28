package dev.trongphu.verifier;

import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.api.ActionTaken;
import dev.trongphu.verifier.api.ActionType;
import dev.trongphu.verifier.api.Flag;
import dev.trongphu.verifier.api.VerifierApiImpl;
import dev.trongphu.verifier.hook.ListenerHooks;
import dev.trongphu.verifier.sched.Schedulers;
import dev.trongphu.verifier.session.Session;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import dev.trongphu.verifier.storage.Repository;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Session flow against a minimal fake server: no real Paper is involved. */
class FlowTest {
    static final class DemoEvent extends Event {
        static final HandlerList HANDLERS = new HandlerList();
        @Override public HandlerList getHandlers() { return HANDLERS; }
    }

    private interface Answer { Object call(String method, Object[] args); }

    @SuppressWarnings("unchecked")
    private static <T> T fake(Class<T> type, Answer answer) {
        return (T) Proxy.newProxyInstance(FlowTest.class.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> {
            if (m.getName().equals("equals")) return p == a[0];
            if (m.getName().equals("hashCode")) return System.identityHashCode(p);
            Object out = answer.call(m.getName(), a);
            if (out != null || !m.getReturnType().isPrimitive()) return out;
            return m.getReturnType() == boolean.class ? false : m.getReturnType() == void.class ? null : 0;
        });
    }

    @SuppressWarnings("unchecked")
    private static void installServer() {
        if (Bukkit.getServer() != null) return;
        ScheduledTask task = fake(ScheduledTask.class, (m, a) -> null);
        GlobalRegionScheduler global = fake(GlobalRegionScheduler.class, (m, a) -> {
            if (m.equals("execute")) ((Runnable) a[1]).run();
            return m.equals("runAtFixedRate") ? task : null;
        });
        AsyncScheduler async = fake(AsyncScheduler.class, (m, a) -> {
            if (m.equals("runNow")) ((Consumer<ScheduledTask>) a[1]).accept(task);
            return task;
        });
        PluginManager plugins = fake(PluginManager.class, (m, a) -> null);
        Bukkit.setServer(fake(Server.class, (m, a) -> switch (m) {
            case "getGlobalRegionScheduler" -> global;
            case "getAsyncScheduler" -> async;
            case "getPluginManager" -> plugins;
            case "getLogger" -> Logger.getLogger("fake-server");
            case "getOnlinePlayers" -> List.of();
            case "getName", "getVersion", "getBukkitVersion", "getMinecraftVersion" -> "fake";
            default -> null;
        }));
    }

    private static Plugin plugin(String name, Path data) {
        PluginMeta meta = fake(PluginMeta.class, (m, a) -> m.equals("getVersion") ? "1.2.3" : null);
        Logger logger = Logger.getLogger("plugin-" + name);
        logger.setUseParentHandlers(false);
        return fake(Plugin.class, (m, a) -> switch (m) {
            case "getName" -> name;
            case "isEnabled" -> true;
            case "getLogger" -> logger;
            case "getDataFolder" -> data.toFile();
            case "getPluginMeta" -> meta;
            default -> null;
        });
    }

    @Test
    void connectFlagLabelDisconnectExportCompare(@TempDir Path dir) throws Exception {
        try {
            Lang.load("vi", null);
            installServer();
        } catch (Throwable unavailable) {
            org.junit.jupiter.api.Assumptions.abort("Không dựng được server giả: " + unavailable);
        }
        Plugin self = plugin("AetherisVerifier", dir);
        Plugin target = plugin("MyAntiCheat", dir);
        Plugin stranger = plugin("Other", dir);
        var config = YamlConfiguration.loadConfiguration(new InputStreamReader(
                FlowTest.class.getResourceAsStream("/config.yml"), java.nio.charset.StandardCharsets.UTF_8));
        Settings settings = Settings.load(config).settings();
        var manager = new SessionManager(self, new Schedulers(self, false), settings,
                new Repository(dir.resolve("v.db")));
        List<String> order = new ArrayList<>();
        RegisteredListener original = new RegisteredListener(new Listener() {}, (l, e) -> order.add("x"),
                EventPriority.NORMAL, target, false);
        DemoEvent.HANDLERS.register(original);
        CommandSender console = fake(CommandSender.class, (m, a) -> m.equals("getName") ? "CONSOLE" : null);
        var api = new VerifierApiImpl(manager);

        api.flag(target, new Flag(null, UUID.randomUUID(), "Fly", "fly", 1, "")); // no session: ignored
        api.flag(null, null);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Session session = manager.connect(console, target).get(10, TimeUnit.SECONDS);
            ids.add(session.id());
            assertTrue(api.isObserving(target));
            assertFalse(api.isObserving(stranger));
            assertNotSame(original, DemoEvent.HANDLERS.getRegisteredListeners()[0]);
            for (int n = 0; n < 200; n++) DemoEvent.HANDLERS.getRegisteredListeners()[0].callEvent(new DemoEvent());

            UUID player = UUID.randomUUID();
            manager.startLabel(player, "Steve", "cheat:fly", "fly-basic", 1);
            api.flag(target, new Flag(UUID.randomUUID(), player, null, null, Double.NaN, "x".repeat(10_000)));
            api.flag(target, new Flag(null, player, "Fly A", "fly", 3, "ok"));
            api.flag(target, new Flag(null, null, "x", "", 1, ""));
            api.action(target, new ActionTaken(null, player, ActionType.SETBACK, "back"));
            api.action(target, null);
            api.checkTiming(target, "FlyA", 1500);
            api.checkTiming(target, null, -1);
            manager.inferAction(player, "kick/ban", "must not be guessed any more");
            Thread.sleep(3100);
            manager.unlabel(player);
            UUID disconnectedBot = UUID.randomUUID();
            manager.startLabel(disconnectedBot, "PV_test", "cheat:fly", "bot:fly", 2);
            manager.playerDisconnected(disconnectedBot, "PV_test", "PlayerQuitEvent");
            manager.botDisconnected(disconnectedBot, "PV_test", "socket closed"); // late Mineflayer left event: no duplicate
            UUID disconnectedHuman = UUID.randomUUID();
            manager.startLabel(disconnectedHuman, "Human", "cheat:fly", "fly-basic", 3);
            manager.playerDisconnected(disconnectedHuman, "Human", "PlayerQuitEvent");
            assertNull(manager.labelOf(disconnectedHuman));
            target.getLogger().log(java.util.logging.Level.SEVERE, "boom", new IllegalStateException("bad"));
            manager.disconnect(console, "myanticheat").get(10, TimeUnit.SECONDS);
            // the SETBACK reported during a cheat window is a reaction with a measured latency
            var reactions = manager.repository().reactions(session.id());
            assertEquals(1, reactions.size());
            assertEquals("SETBACK_TELEPORT", reactions.getFirst().type());
            assertEquals("reported", reactions.getFirst().attribution());
            assertTrue(reactions.getFirst().latencyMillis() >= 0);
            assertTrue(reactions.getFirst().chain().contains("ACTION"));
            assertSame(original, DemoEvent.HANDLERS.getRegisteredListeners()[0], "original listener restored");
        }
        var repo = manager.repository();
        var info = repo.info(ids.getFirst());
        assertEquals("completed", info.session().status());
        assertEquals("1.2.3", info.session().targetVersion());
        assertEquals(2, info.flags());
        assertEquals(1, info.trials());
        assertEquals(1, info.errorGroups());
        var evidence = repo.evidence(ids.getFirst());
        assertTrue(repo.findings(ids.getFirst()).stream().anyMatch(f -> f.status().equals("INSUFFICIENT")
                && f.title().contains("Bot rời")), "bot disconnect must invalidate the run");
        assertTrue(repo.findings(ids.getFirst()).stream().anyMatch(f -> f.status().equals("INSUFFICIENT")
                && f.title().contains("Người chơi rời")), "human disconnect must also invalidate the active trial");
        assertEquals(1, repo.findings(ids.getFirst()).stream().filter(f -> f.title().contains("Bot rời")).count(),
                "the late socket notification must not duplicate the bot finding");
        assertEquals(1, repo.info(ids.getFirst()).trials(),
                "a bot disconnected mid-trial must not be recorded as an additional completed sample");
        assertTrue(repo.findings(ids.getFirst()).stream().anyMatch(f -> f.status().equals("INSUFFICIENT")
                && f.title().contains("PacketEvents")), "missing packet capture must be explicit");
        assertEquals("unknown", evidence.getFirst().check());
        assertEquals(-1, evidence.getFirst().vl());
        assertEquals(2000, evidence.getFirst().detail().length());
        assertEquals(1, repo.actions(ids.getFirst()).size());
        assertFalse(repo.actions(ids.getFirst()).getFirst().inferred());
        assertTrue(info.session().statsJson().contains("check:FlyA"));
        assertTrue(info.perfSamples() > 0);
        var files = manager.export(console, ids.getFirst(), Set.of("json", "html", "csv")).get(10, TimeUnit.SECONDS);
        assertEquals(3, files.size());
        var exporter = new dev.trongphu.verifier.report.ReportExporter(repo,
                new dev.trongphu.verifier.eval.Evaluator(Map.of(), 1000, 3000), dir);
        var a = exporter.summary(ids.getFirst());
        var same = dev.trongphu.verifier.eval.Comparator.compare(a, a,
                dev.trongphu.verifier.eval.Comparator.Thresholds.defaults());
        assertTrue(same.items().stream().noneMatch(i -> i.verdict() == dev.trongphu.verifier.eval.Comparator.Verdict.FAIL
                || i.verdict() == dev.trongphu.verifier.eval.Comparator.Verdict.WARN), "identical: no regression");
        Path sample = Path.of("/tmp/sample-report.html");
        Files.copy(files.stream().filter(f -> f.toString().endsWith(".html")).findFirst().orElseThrow(), sample,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        manager.shutdown();
        DemoEvent.HANDLERS.unregister(original);
    }

    /** Cost added by the timing proxy around an empty listener. Prints the measured number. */
    @Test
    void wrapperOverhead() throws Exception {
        Plugin target = plugin("Bench", Path.of("."));
        class Bench extends Event {
            @Override public HandlerList getHandlers() { return DemoEvent.HANDLERS; }
        }
        RegisteredListener raw = new RegisteredListener(new Listener() {}, (l, e) -> {}, EventPriority.NORMAL, target, false);
        DemoEvent.HANDLERS.register(raw);
        ListenerHooks hooks = new ListenerHooks(target, (l, t) -> {});
        hooks.wrap();
        RegisteredListener wrapped = DemoEvent.HANDLERS.getRegisteredListeners()[0];
        Event event = new Bench();
        int n = 2_000_000;
        double plain = 0, timed = 0;
        for (int round = 0; round < 8; round++) {
            long a = System.nanoTime();
            for (int i = 0; i < n; i++) raw.callEvent(event);
            long b = System.nanoTime();
            for (int i = 0; i < n; i++) wrapped.callEvent(event);
            long c = System.nanoTime();
            plain = (b - a) / (double) n;
            timed = (c - b) / (double) n;
        }
        hooks.unwrap();
        DemoEvent.HANDLERS.unregister(raw);
        System.out.printf("BENCH raw=%.1fns wrapped=%.1fns added=%.1fns%n", plain, timed, timed - plain);
        assertTrue(timed - plain < 1000, "less than 1 µs added");
    }
}
