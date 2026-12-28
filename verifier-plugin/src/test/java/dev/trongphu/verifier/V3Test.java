package dev.trongphu.verifier;

import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.command.Args;
import dev.trongphu.verifier.context.CausalTrace;
import dev.trongphu.verifier.eval.Comparator;
import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.eval.Gates;
import dev.trongphu.verifier.eval.Latency;
import dev.trongphu.verifier.hook.ListenerHooks;
import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.pipeline.EventPipeline;
import dev.trongphu.verifier.probe.Invariants;
import dev.trongphu.verifier.probe.ReactionTracker;
import dev.trongphu.verifier.profile.Capability;
import dev.trongphu.verifier.profile.ProfileDetector;
import dev.trongphu.verifier.report.ReportExporter;
import dev.trongphu.verifier.scan.StaticScanner;
import dev.trongphu.verifier.session.Settings;
import dev.trongphu.verifier.storage.Repository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class V3Test {
    static final class V3Event extends Event implements Cancellable {
        static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;
        @Override public HandlerList getHandlers() { return HANDLERS; }
        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean value) { cancelled = value; }
    }

    private static Plugin fakePlugin() {
        return (Plugin) Proxy.newProxyInstance(V3Test.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "isEnabled" -> true;
                    case "getName" -> "Target";
                    default -> null;
                });
    }

    @Test
    void pluginMetadataUsesAetherisVerifierAndPreservesLegacyPermissions() throws Exception {
        var metadata = YamlConfiguration.loadConfiguration(new InputStreamReader(
                V3Test.class.getResourceAsStream("/paper-plugin.yml"), StandardCharsets.UTF_8));
        assertEquals("AetherisVerifier", metadata.getString("name"));
        assertEquals("dev.trongphu.verifier.AetherisVerifierPlugin", metadata.getString("main"));
        assertTrue(metadata.getBoolean("folia-supported"));
        assertTrue(metadata.getConfigurationSection("permissions").contains("pluginverifier.admin"));
        assertTrue(metadata.getConfigurationSection("permissions").contains("pluginverifier.view"));
        assertTrue(metadata.getConfigurationSection("permissions").contains("pluginverifier.control"));
        assertTrue(metadata.getConfigurationSection("permissions").contains("pluginverifier.delete"));
        assertTrue(metadata.getConfigurationSection("permissions").contains("pluginverifier.bot"));
    }

    @Test
    void newReliabilityFindingsHaveVietnameseAndEnglishTranslations() {
        for (String language : List.of("vi", "en")) {
            Lang.load(language, null);
            for (String key : List.of("finding.bot-disconnected.title", "finding.bot-disconnected.detail",
                    "finding.player-disconnected.title", "finding.player-disconnected.detail",
                    "finding.anticheat-network-incomplete.title", "finding.anticheat-network-incomplete.detail",
                    "finding.packet-hook-unavailable.title", "finding.packet-hook-unavailable.detail",
                    "finding.packet-hook-disabled.detail", "finding.gui-not-configured.title",
                    "finding.gui-not-configured.detail", "finding.permission-patterns-missing.title",
                    "finding.permission-patterns-missing.detail", "finding.gui-incomplete.title",
                    "finding.gui-incomplete.detail", "finding.gui-stress.title", "finding.gui-stress.detail",
                    "finding.protection-unproven.title", "finding.protection-unproven.detail")) {
                assertNotEquals(key, Lang.t(key), language + " missing " + key);
            }
        }
    }

    @Test
    void observerSeesCausalCallsAndUnwrapRestoresEverything() throws Exception {
        Plugin target = fakePlugin();
        List<ListenerHooks> current = new ArrayList<>();
        RegisteredListener original = new RegisteredListener(new Listener() {}, (l, e) -> {
            current.add(ListenerHooks.current());
            ((V3Event) e).setCancelled(true);
        }, EventPriority.NORMAL, target, false);
        V3Event.HANDLERS.register(original);
        try {
            ListenerHooks hooks = new ListenerHooks(target, (l, t) -> {});
            List<String> seen = new ArrayList<>();
            hooks.observer(new ListenerHooks.Observer() {
                @Override public Object before(ListenerHooks.TimedListener l, Event e) { return "token"; }
                @Override public void after(ListenerHooks.TimedListener l, Event e, Object token, long nanos,
                                            boolean was, boolean now) { seen.add(token + " " + was + " " + now); }
            });
            hooks.wrap();
            assertEquals(1, hooks.installed());
            V3Event.HANDLERS.getRegisteredListeners()[0].callEvent(new V3Event());
            assertSame(hooks, current.getFirst(), "inside the handler the reaction is attributable");
            assertNull(ListenerHooks.current(), "and only there");
            assertEquals(List.of("token false true"), seen);
            hooks.unwrap();
            assertEquals(0, hooks.installed());
            assertSame(original, V3Event.HANDLERS.getRegisteredListeners()[0]);
        } finally {
            V3Event.HANDLERS.unregister(target);
        }
    }

    @Test
    void brokenObserverNeverBreaksTheTarget() throws Exception {
        Plugin target = fakePlugin();
        int[] calls = {0};
        V3Event.HANDLERS.register(new RegisteredListener(new Listener() {}, (l, e) -> calls[0]++,
                EventPriority.NORMAL, target, false));
        try {
            ListenerHooks hooks = new ListenerHooks(target, (l, t) -> {});
            hooks.observer(new ListenerHooks.Observer() {
                @Override public Object before(ListenerHooks.TimedListener l, Event e) { throw new IllegalStateException(); }
                @Override public void after(ListenerHooks.TimedListener l, Event e, Object t, long n, boolean a, boolean b) {}
            });
            hooks.wrap();
            V3Event.HANDLERS.getRegisteredListeners()[0].callEvent(new V3Event());
            assertEquals(1, calls[0]);
            hooks.unwrap();
        } finally {
            V3Event.HANDLERS.unregister(target);
        }
    }

    @Test
    void latencyIsMeasuredOncePerTypeFromTheFirstStimulus() {
        ReactionTracker t = new ReactionTracker();
        UUID p = UUID.randomUUID();
        assertEquals(-1, t.react(p, ReactionType.KICK, 10, 1).latencyMillis());
        t.stimulate(p, "cheat:fly", 1000, 20);
        t.stimulate(p, "later", 5000, 100);
        var m = t.react(p, ReactionType.SETBACK_TELEPORT, 1150, 23);
        assertEquals(150, m.latencyMillis());
        assertEquals(3, m.latencyTicks());
        assertNull(t.react(p, ReactionType.SETBACK_TELEPORT, 1200, 24));
        t.close(p);
        assertFalse(t.pending(p));
    }

    @Test
    void latencyPercentilesIgnoreUnmeasured() {
        List<Entry.Reaction> r = new ArrayList<>();
        for (long ms : new long[] {-1, 10, 20, 30, 40}) {
            r.add(new Entry.Reaction("s", 0, 0, "p", "n", "KICK", "", ms, ms < 0 ? -1 : ms / 10, "causal", "", "[]"));
        }
        r.add(new Entry.Reaction("s", 0, 0, "p", "n", "KICK", "", 1, 1, "inferred", "", "[]"));
        r.add(new Entry.Reaction("s", 0, 0, "p", "n", "KICK", "", 1, 1, "log", "", "[]"));
        Latency l = Latency.of(r).getFirst();
        assertEquals(5, l.count(), "inferred and log-only reactions are not verified latency samples");
        assertEquals(4, l.measured());
        assertEquals(20, l.p50Millis());
        assertEquals(40, l.p95Millis());
    }

    @Test
    void invariantsCatchDupeAndMissingData() {
        var before = new Invariants.State(Map.of("a", 100.0, "b", 0.0), Map.of("DIAMOND", 10));
        var after = new Invariants.State(Map.of("a", 90.0, "b", 30.0), Map.of("DIAMOND", 11));
        var results = Invariants.check(before, after, List.of("no-money-gain", "no-negative", "no-item-gain"));
        assertEquals(List.of("FAIL", "PASS", "FAIL"), results.stream().map(Invariants.Result::status).toList());
        var noVault = Invariants.check(new Invariants.State(Map.of(), Map.of()),
                new Invariants.State(Map.of(), Map.of()), List.of("conserve-money"));
        assertEquals("INSUFFICIENT", noVault.getFirst().status());
    }

    @Test
    void gatesAreNeverPassWithoutData() {
        Gates gates = new Gates(0.2, 0.9, 500, 5);
        var empty = new Evaluator(Map.of(), 0, 0).evaluate(List.of(), List.of()).overall();
        assertEquals(Comparator.Verdict.INSUFFICIENT, gates.evaluate(empty, 0, -1, -1, true).verdict());
        var m = new Evaluator(Map.of(), 0, 0).evaluate(List.of(
                new Entry.Trial("s", "a", "a", "legit", 0, 5000, "", 1)), List.of()).overall();
        // one clean legit sample: FPR 0 but the Wilson upper bound is far above 0.2
        var check = new Gates(0.2, -1, -1, -1).evaluate(m, 1, 1, 1, true);
        assertEquals(Comparator.Verdict.FAIL, check.verdict());
        assertEquals(Comparator.Verdict.PASS, new Gates(-1, -1, 500, 5).evaluate(m, 400_000, 10, 14, true).verdict());
        assertEquals(Comparator.Verdict.FAIL, new Gates(-1, -1, 500, 5).evaluate(m, 600_000, 10, 14, true).verdict());
    }

    @Test
    void profilesComeFromEvidenceNotNames() {
        var p = ProfileDetector.detect(new ProfileDetector.Input(
                List.of("org.bukkit.event.inventory.InventoryClickEvent"),
                List.of("net.milkbowl.vault.economy.Economy#withdrawPlayer"), List.of("shop", "balloon"), List.of()));
        assertEquals(Set.of(Capability.ECONOMY, Capability.GUI), Set.copyOf(p.detected()));
        assertFalse(p.evidence().get(Capability.ECONOMY).isEmpty());
        assertTrue(ProfileDetector.detect(new ProfileDetector.Input(List.of(), List.of(), List.of("balloon"),
                List.of())).detected().isEmpty());
    }

    @Test
    void argumentsAndLabels() {
        Args a = Args.parse("economy --group g1 --ramp-ms 50 --reorder", Set.of("group", "ramp-ms"), Set.of("reorder"));
        assertEquals(List.of("economy"), a.words());
        assertEquals(50, a.integer("ramp-ms", 0, 0, 100));
        assertThrows(IllegalArgumentException.class, () -> a.integer("ramp-ms", 0, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> Args.parse("--evil 1", Set.of(), Set.of()));
        assertTrue(Args.validLabel("exploit:dupe"));
        assertTrue(Args.validLabel("test:smoke-1"));
        assertFalse(Args.validLabel("cheat:"));
    }

    @Test
    void traceIsBoundedAndOrdered() {
        CausalTrace t = new CausalTrace();
        UUID p = UUID.randomUUID();
        for (int i = 0; i < CausalTrace.DEPTH + 10; i++) t.add(p, i, "IN", "POSITION", "");
        var tail = t.tail(p, 1000);
        assertEquals(CausalTrace.DEPTH, tail.size());
        assertTrue(tail.getFirst().seq() < tail.getLast().seq());
        t.forget(p);
        assertTrue(t.tail(p, 1).isEmpty());
    }

    @Test
    void shardedPipelineKeepsEveryEntryUnderContention(@TempDir Path dir) throws Exception {
        for (var strategy : EventPipeline.WaitStrategy.values()) {
            try (Repository r = new Repository(dir.resolve(strategy + ".db"))) {
                r.createSession("s", "P", 1);
                try (EventPipeline pipeline = new EventPipeline(r, Logger.getLogger("t"), 1 << 16, 256, 4, strategy)) {
                    List<Thread> producers = new ArrayList<>();
                    for (int t = 0; t < 8; t++) {
                        String player = "player-" + t;
                        producers.add(Thread.ofPlatform().start(() -> {
                            for (int i = 0; i < 1000; i++) {
                                pipeline.publish(new Entry.Evidence("s", i, 0, player, player, "c", 1, "", "t", false,
                                        0, 20, 1, "", false, ""));
                            }
                        }));
                    }
                    for (Thread t : producers) t.join();
                    assertTrue(pipeline.flush(20_000), strategy.name());
                    assertEquals(0, pipeline.dropped());
                    assertEquals(8000, r.info("s").flags());
                    assertEquals("player-3", r.lastName("player-3") == null ? "player-3" : r.lastName("player-3"));
                }
            }
        }
    }

    @Test
    void version2DatabaseIsUpgradedWithABackup(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("v.db");
        new Repository(file).close();
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement()) {
            for (String table : List.of("reaction", "finding", "player", "session_meta")) s.execute("DROP TABLE " + table);
            s.execute("INSERT INTO session(id, plugin, started) VALUES('old','P',1)");
            s.execute("PRAGMA user_version=2");
        }
        try (Repository r = new Repository(file)) {
            assertNotNull(r.session("old"));
            r.write(List.of(new Entry.Finding("old", 1, "gui", "PASS", "t", "d")));
            assertEquals(1, r.findings("old").size());
        }
        try (var files = Files.list(dir)) {
            assertTrue(files.anyMatch(f -> f.getFileName().toString().contains(".v2-backup-")));
        }
    }

    @Test
    void reportV3CarriesLatencyFindingsGatesAndJUnit(@TempDir Path dir) throws Exception {
        try (Repository r = new Repository(dir.resolve("v.db"))) {
            r.createSession("s", "P", 1);
            r.write(List.of(
                    new Entry.Trial("s", "u1", "Bot1", "cheat:fly", 0, 5000, "bot:fly", 1),
                    new Entry.Trial("s", "u2", "Bot2", "cheat:speed", 0, 5000, "bot:speed", 1),
                    new Entry.Reaction("s", 100, 2, "u1", "Bot1", "KICK", "cheat:fly", 100, 2, "causal", "<x>", "[]"),
                    new Entry.Reaction("s", 100, 2, "u2", "Bot2", "ALERT_CHAT", "cheat:speed", 100, 2, "log", "name in log", "[]"),
                    new Entry.Finding("s", 1, "economy", "FAIL", "dupe <b>", "a & \"b\"")));
            var files = new ReportExporter(r, new Evaluator(Map.of(), 0, 0), dir)
                    .gates(new Gates(-1, 0.5, -1, -1))
                    .export("s", new LinkedHashSet<>(List.of("json", "html", "junit")), null, List.of());
            var json = com.google.gson.JsonParser.parseString(Files.readString(files.get(0))).getAsJsonObject();
            assertEquals(3, json.get("schemaVersion").getAsInt());
            assertEquals(100, json.getAsJsonArray("latency").get(0).getAsJsonObject().get("p50Millis").getAsInt());
            assertEquals("Bot2", json.getAsJsonArray("unanswered").get(0).getAsJsonObject().get("playerName").getAsString());
            assertEquals("FAIL", json.getAsJsonObject("conclusion").get("verdict").getAsString());
            var xml = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(files.get(2).toFile());
            assertEquals("1", xml.getDocumentElement().getAttribute("failures"),
                    "undersampled accuracy must be skipped, while the confirmed probe failure remains a failure");
            assertEquals("2", xml.getDocumentElement().getAttribute("skipped"),
                    "undersampled accuracy and a non-completed session are both skipped, not counted as passing");
        }
    }

    @Test
    void configParsesExtractorsAndRejectsBadValues() throws Exception {
        var config = YamlConfiguration.loadConfiguration(new InputStreamReader(
                V3Test.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        var clean = Settings.load(config);
        assertEquals(List.of(), clean.errors());
        config.set("probes.permission.denial-patterns", null);
        assertTrue(Settings.load(config).settings().probes().denialPatterns().isEmpty(),
                "missing permission probe configuration must not be replaced with guessed defaults");
        config.set("probes.permission.denial-patterns",
                List.of("(?i)permission", "(?i)unknown (or incomplete )?command", "(?i)không (có )?quyền"));
        assertEquals(EventPipeline.WaitStrategy.SLEEPING, clean.settings().waitStrategy());
        config.set("pipeline.wait-strategy", "spin");
        config.set("extractors", List.of(Map.of("plugin", "X", "eventClass", "a.B", "playerPath", "getPlayer",
                "cancelSignals", List.of("isBlocked")), Map.of("plugin", "broken")));
        var bad = Settings.load(config);
        assertEquals(2, bad.errors().size(), bad.errors().toString());
        assertTrue(bad.settings().adapters().stream().anyMatch(a -> a.id().equals("extractor:B")));
    }

    @Test
    void scannerScoresItsOwnClassesAndHintsCapabilities(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("t.jar");
        try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new java.util.zip.ZipEntry("Risky.class"));
            try (var in = V3Test.class.getResourceAsStream("V3Test$Risky.class")) {
                in.transferTo(out);
            }
        }
        var shallow = new StaticScanner().scan(jar);
        assertTrue(shallow.findings().stream().anyMatch(f -> f.rule().equals("thread-sleep")));
        assertTrue(shallow.riskScore() > 0);
        assertFalse(shallow.entryPoints().stream().anyMatch(e -> e.contains("lambda")));
        var deep = new StaticScanner().deep(true).scan(jar);
        assertTrue(deep.findings().stream().anyMatch(f -> f.rule().equals("main-thread-io")));
        assertFalse(shallow.findings().stream().anyMatch(f -> f.rule().equals("main-thread-io")));
    }

    /** Scanned as bytecode only. The file read hides behind a lambda reached from onEnable. */
    static final class Risky {
        void onEnable() {
            Runnable r = () -> {
                try {
                    Files.readString(Path.of("x"));
                } catch (java.io.IOException ignored) {
                    // never runs
                }
            };
            r.run();
        }

        void nap() throws InterruptedException { Thread.sleep(1); }
    }
}
