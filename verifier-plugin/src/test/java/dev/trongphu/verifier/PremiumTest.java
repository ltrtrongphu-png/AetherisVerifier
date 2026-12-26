package dev.trongphu.verifier;

import dev.trongphu.verifier.bot.AutoTestPlan;
import dev.trongphu.verifier.bot.CommandBlocklist;
import dev.trongphu.verifier.bot.ControlServer;
import dev.trongphu.verifier.bot.JUnitXml;
import dev.trongphu.verifier.bot.SafetyGuard;
import dev.trongphu.verifier.bot.Suite;
import dev.trongphu.verifier.bot.TestResult;
import dev.trongphu.verifier.bot.Trend;
import dev.trongphu.verifier.errors.ErrorCollector;
import dev.trongphu.verifier.eval.Comparator;
import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.eval.Stats;
import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.model.ListenerStats;
import dev.trongphu.verifier.perf.PerfSampler;
import dev.trongphu.verifier.report.Csv;
import dev.trongphu.verifier.report.ReportExporter;
import dev.trongphu.verifier.scan.Rules;
import dev.trongphu.verifier.scan.StaticScanner;
import dev.trongphu.verifier.scenario.RoundMachine;
import dev.trongphu.verifier.scenario.Scenario;
import dev.trongphu.verifier.scenario.Yml;
import dev.trongphu.verifier.session.Settings;
import dev.trongphu.verifier.storage.Repository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.jar.JarOutputStream;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.*;

class PremiumTest {
    // ---- statistics

    @Test
    void zeroSamplesGiveNoNumbers() {
        assertNull(Stats.ratio(0, 0));
        assertNull(Stats.wilson(0, 0));
        assertNull(Stats.f1(null, 0.5));
        assertEquals(0.0, Stats.f1(0.0, 0.0));
        var empty = new Evaluator(Map.of(), 0, 0).evaluate(List.of(), List.of());
        assertNull(empty.overall().recall);
        assertNull(empty.overall().recallCi);
        assertNull(empty.firstFlag().medianMillis());
    }

    @Test
    void wilsonMatchesKnownValues() {
        var i = Stats.wilson(8, 10);
        assertEquals(0.4902, i.low(), 1e-3);
        assertEquals(0.9433, i.high(), 1e-3);
        assertEquals(0.0, Stats.wilson(0, 30).low(), 1e-12);
        assertEquals(1.0, Stats.wilson(30, 30).high(), 1e-12);
    }

    @Test
    void declaredCategoryBeatsCheckNameAndBotsAreSeparate() {
        var evidence = new Entry.Evidence("s", 700, 0, "a", "a", "TypeB", 1, "", "api", false, 0, 20, 1, "",
                false, "", "fly", null);
        var trials = List.of(new Entry.Trial("s", "a", "a", "cheat:fly", 0, 5000, "bot:fly@0", 1),
                new Entry.Trial("s", "b", "b", "legit", 0, 5000, "legit-parkour", 1));
        var r = new Evaluator(Map.of("fly", List.of("fly")), 0, 1000, 30).evaluate(trials, List.of(evidence));
        assertEquals(1, r.bots().tp);
        assertEquals(1, r.humans().tn);
        assertEquals(700L, r.firstFlag().medianMillis());
        assertEquals(2, r.warnings().size());
        assertEquals(1.0, r.overall().f1);
    }

    // ---- comparison

    private static Comparator.Summary summary(long p99, int tp, int fn, int fp, int tn, Map<String, Long> errors,
                                              long dropped) {
        var m = new Evaluator.Matrix();
        m.tp = tp;
        m.fn = fn;
        m.fp = fp;
        m.tn = tn;
        m.recall = Stats.ratio(tp, tp + fn);
        m.falsePositiveRate = Stats.ratio(fp, fp + tn);
        return new Comparator.Summary("s", 10, Map.of("L|E", new Comparator.Perf(1000, p99)), errors, m, dropped, 0, false);
    }

    @Test
    void comparisonVerdicts() {
        var t = Comparator.Thresholds.defaults();
        var base = summary(1_000_000, 40, 0, 0, 40, Map.of("x", 2L), 0);
        assertEquals(Comparator.Verdict.PASS, Comparator.compare(base, base, t).verdict());
        assertEquals(Comparator.Verdict.FAIL,
                Comparator.compare(base, summary(3_000_000, 40, 0, 0, 40, Map.of("x", 2L), 0), t).verdict());
        assertEquals(Comparator.Verdict.FAIL,
                Comparator.compare(base, summary(1_000_000, 30, 10, 0, 40, Map.of("x", 2L), 0), t).verdict());
        assertEquals(Comparator.Verdict.FAIL,
                Comparator.compare(base, summary(1_000_000, 40, 0, 0, 40, Map.of("x", 2L, "y", 1L), 0), t).verdict());
        assertEquals(Comparator.Verdict.WARN,
                Comparator.compare(base, summary(1_000_000, 40, 0, 0, 40, Map.of("x", 9L), 0), t).verdict());
        assertEquals(Comparator.Verdict.INSUFFICIENT,
                Comparator.compare(base, summary(1_000_000, 40, 0, 0, 40, Map.of("x", 2L), 1), t).verdict());
        assertEquals(Comparator.Verdict.INSUFFICIENT,
                Comparator.compare(base, summary(1_000_000, 5, 0, 0, 5, Map.of("x", 2L), 0), t).verdict());
    }

    // ---- database

    @Test
    void version100DatabaseUpgradesAndStillExports(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("verifier.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + db); var s = c.createStatement()) {
            s.execute("CREATE TABLE session(id TEXT PRIMARY KEY, plugin TEXT NOT NULL, started INTEGER NOT NULL,"
                    + " ended INTEGER NOT NULL DEFAULT 0, scan TEXT, stats TEXT)");
            s.execute("CREATE TABLE evidence(session TEXT NOT NULL, time INTEGER, tick INTEGER, player_id TEXT,"
                    + " player_name TEXT, check_name TEXT, vl REAL, detail TEXT, source TEXT, cancelled INTEGER,"
                    + " ping INTEGER, tps REAL, mspt REAL, context TEXT, suspect INTEGER, reason TEXT)");
            s.execute("CREATE TABLE action(session TEXT NOT NULL, time INTEGER, player_id TEXT, type TEXT, detail TEXT)");
            s.execute("CREATE TABLE trial(session TEXT NOT NULL, player_id TEXT, player_name TEXT, label TEXT,"
                    + " started INTEGER, ended INTEGER)");
            s.execute("CREATE TABLE failure(session TEXT NOT NULL, time INTEGER, listener TEXT, event TEXT, error TEXT)");
            s.execute("INSERT INTO session VALUES('old','Demo',1,2,NULL,'[]')");
            s.execute("INSERT INTO evidence VALUES('old',5,0,'p','n','Fly',1,'d','t',0,1,20,1,'',0,'')");
            s.execute("INSERT INTO action VALUES('old',6,'p','kick/ban','x')");
            s.execute("INSERT INTO trial VALUES('old','p','n','cheat:fly',0,9000)");
        }
        try (Repository r = new Repository(db)) {
            assertEquals("completed", r.session("old").status());
            assertEquals("", r.evidence("old").getFirst().category());
            assertTrue(r.actions("old").getFirst().inferred());
            assertEquals(2, new ReportExporter(r, new Evaluator(Map.of(), 0, 0), dir.resolve("out"))
                    .export("old", true, true, null, List.of()).size());
            assertEquals(1, r.sessions("demo", 0, 10).size());
            r.createSession("new", "Demo", 10);
            assertEquals(1, r.markInterrupted());
            assertEquals("interrupted", r.session("new").status());
            assertTrue(r.delete("old"));
        }
        try (var files = Files.list(dir)) {
            assertEquals(1, files.filter(f -> f.getFileName().toString().contains("v1-backup")).count());
        }
        try (Repository again = new Repository(db)) {
            assertNotNull(again.session("new"));
        }
    }

    @Test
    void corruptDatabaseIsRefusedAndLeftAlone(@TempDir Path dir) throws Exception {
        Path db = dir.resolve("verifier.db");
        byte[] junk = "not a database, but long enough to have a header".repeat(20).getBytes();
        Files.write(db, junk);
        assertThrows(SQLException.class, () -> new Repository(db));
        assertArrayEquals(junk, Files.readAllBytes(db));
    }

    @Test
    void retentionRemovesOldSessions(@TempDir Path dir) throws Exception {
        try (Repository r = new Repository(dir.resolve("v.db"))) {
            r.createSession("a", "P", 1);
            r.saveStats("a", "[]", 2);
            r.createSession("b", "P", 1);
            assertEquals(1, r.cleanup(1000, 0, 10_000), "running sessions are kept");
            assertNull(r.session("a"));
            assertNotNull(r.session("b"));
        }
    }

    // ---- reports

    @Test
    void csvBlocksFormulas() {
        assertEquals("'=1+1", Csv.cell("=1+1"));
        assertEquals("\"'@x,\"\"y\"\"\"", Csv.cell("@x,\"y\""));
        assertEquals("-1.0", Csv.cell(-1.0));
    }

    @Test
    void largeReportIsWritten(@TempDir Path dir) throws Exception {
        try (Repository r = new Repository(dir.resolve("v.db"))) {
            r.createSession("s", "P", 1);
            var batch = new java.util.ArrayList<Entry>();
            for (int i = 0; i < 50_000; i++) {
                batch.add(new Entry.Evidence("s", i, 0, "p", "n", "Fly", 1, "</script><img>", "t", false, 1, 20,
                        1, "", false, ""));
            }
            r.write(batch);
            var files = new ReportExporter(r, new Evaluator(Map.of(), 0, 0), dir)
                    .export("s", new java.util.LinkedHashSet<>(List.of("json", "html", "csv")), null, List.of());
            assertTrue(Files.readString(files.get(0)).startsWith("{\"schemaVersion\":3"));
            assertFalse(Files.readString(files.get(1)).contains("</script><img>"));
            assertEquals(50_001, Files.readAllLines(files.get(2)).size());
        }
    }

    // ---- errors and performance

    @Test
    void errorsAreGroupedByStack() {
        ErrorCollector c = new ErrorCollector();
        for (int i = 0; i < 3; i++) c.add(new IllegalStateException("boom " + i));
        Exception other = new RuntimeException("x");
        c.add(other);
        c.add(other); // the same instance must not be counted twice
        assertEquals(2, c.snapshot().size());
        assertEquals(4, c.total());
    }

    @Test
    void samplerReportsIntervalsNotTotals() {
        ListenerStats s = new ListenerStats("l", "e", "NORMAL", false);
        PerfSampler sampler = new PerfSampler();
        for (int i = 0; i < 100; i++) s.record(10_000_000, false, false);
        assertEquals(100, sampler.sample(List.of(s), 1).getFirst().calls());
        for (int i = 0; i < 10; i++) s.record(1_000, false, false);
        var second = sampler.sample(List.of(s), 2).getFirst();
        assertEquals(10, second.calls());
        assertTrue(second.p99() < 2_000, "old slow calls must not leak into the new interval");
        assertTrue(sampler.sample(List.of(s), 3).isEmpty());
    }

    // ---- scanner

    /** One generated jar per built-in rule. */
    @Test
    void everyBuiltInRuleIsDetected(@TempDir Path dir) throws Exception {
        var rules = Rules.load(null);
        assertTrue(rules.warnings().isEmpty());
        for (var rule : rules.rules()) {
            Path jar = jar(dir.resolve(rule.id() + ".jar"), "name: X\n", rule.owner().replace('.', '/'), rule.method());
            var findings = new StaticScanner().scan(jar).findings();
            assertTrue(findings.stream().anyMatch(f -> f.rule().equals(rule.id())
                    && f.evidence().getFirst().equals("x.L#on")), rule.id());
        }
    }

    @Test
    void foliaSchedulerAndMainThreadIoAndBrokenJars(@TempDir Path dir) throws Exception {
        var folia = new StaticScanner().scan(jar(dir.resolve("f.jar"), "name: X\nfolia-supported: true\n",
                "org/bukkit/scheduler/BukkitScheduler", "runTask"));
        assertTrue(folia.findings().stream().anyMatch(f -> f.rule().equals("folia-bukkit-scheduler")));
        var io = new StaticScanner().scan(jar(dir.resolve("i.jar"), "name: X\n", "java/nio/file/Files", "readString"));
        assertTrue(io.findings().stream().anyMatch(f -> f.rule().equals("main-thread-io")));
        Path broken = Files.writeString(dir.resolve("b.jar"), "this is not a zip");
        assertFalse(new StaticScanner().scan(broken).warnings().isEmpty());
    }

    private static Path jar(Path path, String yml, String owner, String method) throws Exception {
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "x/L", null, "java/lang/Object", null);
        var m = w.visitMethod(Opcodes.ACC_PUBLIC, "on", "(Lorg/bukkit/event/player/PlayerMoveEvent;)V", null, null);
        m.visitAnnotation("Lorg/bukkit/event/EventHandler;", true).visitEnd();
        m.visitCode();
        m.visitMethodInsn(Opcodes.INVOKESTATIC, owner, method, "()V", false);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        w.visitEnd();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new ZipEntry("plugin.yml"));
            out.write(yml.getBytes());
            out.putNextEntry(new ZipEntry("x/L.class"));
            out.write(w.toByteArray());
        }
        return path;
    }

    // ---- scenarios, config, language

    private static String resource(String name) throws Exception {
        try (var in = PremiumTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void shippedScenariosAndRounds() throws Exception {
        var all = Scenario.parse(resource("/scenarios.yml"));
        assertEquals(5, all.size());
        var bad = assertThrows(Yml.Error.class, () -> Scenario.parse("scenarios:\n  a:\n    label: fly\n"));
        assertTrue(bad.getMessage().startsWith("dòng 3"), bad.getMessage());

        var m = new RoundMachine(new Scenario("s", "legit", 1, 2, 1, 2, ""));
        assertEquals(RoundMachine.Event.START_LABEL, m.tick());
        assertTrue(m.discard());
        assertEquals(0, m.completed());
        m.tick();                                   // rest ends
        assertEquals(RoundMachine.Event.START_LABEL, m.tick());
        m.tick();
        assertEquals(RoundMachine.Event.FINISHED, m.tick());
        assertEquals(1, m.completed());
    }

    @Test
    void shippedConfigIsValidAndBadKeysAreNamed() throws Exception {
        var config = YamlConfiguration.loadConfiguration(new InputStreamReader(
                PremiumTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        var loaded = Settings.load(config);
        assertEquals(List.of(), loaded.errors());
        assertFalse(loaded.settings().bots().enabled());
        config.set("adapters.removed-legacy-adapter", true); // unknown adapter keys are ignored
        assertEquals(List.of(), Settings.load(config).errors());
        config.set("bots.max-bots", 500);
        config.set("retention.max-days", "abc");
        var errors = String.join("\n", Settings.load(config).errors());
        assertTrue(errors.contains("bots.max-bots") && errors.contains("retention.max-days"), errors);
    }

    @Test
    void oldConfigGainsNewKeysAndKeepsUserValues() throws Exception {
        var user = new YamlConfiguration();
        user.loadFromString("pipeline:\n  ring-capacity: 99\ncheck-categories:\n  fly: [mine]\nadapters:\n  removed-legacy-adapter: true\n");
        var defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(
                PremiumTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        assertTrue(dev.trongphu.verifier.session.ConfigMerge.addMissing(user, defaults));
        assertEquals(99, user.getInt("pipeline.ring-capacity"));
        assertEquals(List.of("mine"), user.getStringList("check-categories.fly"));
        assertFalse(user.contains("check-categories.speed"));
        assertTrue(user.contains("bots.matrix.pings"));
        var reread = new YamlConfiguration();
        reread.loadFromString(user.saveToString());
        assertEquals(List.of(), Settings.load(reread).errors());
        assertFalse(dev.trongphu.verifier.session.ConfigMerge.addMissing(reread, defaults));
    }

    @Test
    void bothLanguagesHaveTheSameKeys() throws Exception {
        Pattern key = Pattern.compile("(?m)^\"([^\"]+)\":");
        var vi = key.matcher(resource("/lang/vi.yml")).results().map(r -> r.group(1)).toList();
        var en = key.matcher(resource("/lang/en.yml")).results().map(r -> r.group(1)).toList();
        assertEquals(vi, en);
        Lang.load("en", null);
        assertEquals("Deleted s1.", Lang.t("delete.ok", "s1"));
    }

    // ---- bots

    @Test
    void guardNeedsEveryCondition() {
        assertTrue(SafetyGuard.check(true, true, "127.0.0.1", false).isEmpty());
        assertEquals(1, SafetyGuard.check(false, true, "127.0.0.1", false).size());
        assertEquals(1, SafetyGuard.check(true, false, "127.0.0.1", false).size());
        assertEquals(1, SafetyGuard.check(true, true, "", false).size());
        assertEquals(1, SafetyGuard.check(true, true, "0.0.0.0", false).size());
        assertEquals(1, SafetyGuard.check(true, true, "127.0.0.1", true).size());
    }

    @Test
    void dangerousCommandsAreBlocked() {
        for (String line : List.of("/stop", "minecraft:op x", "/bukkit:reload", "/shop delete all", "ban a",
                "/execute as @a run op x", "/whitelist off")) {
            assertTrue(CommandBlocklist.blocked(line, List.of()), line);
        }
        assertTrue(CommandBlocklist.blocked("/halt", List.of("stop")));
        assertFalse(CommandBlocklist.blocked("/shop sell 5", List.of()));
    }

    @Test
    void sameSeedSameSteps() {
        var commands = List.of(new AutoTestPlan.Cmd("shop", "shop.use", List.of()),
                new AutoTestPlan.Cmd("stop", null, List.of()));
        var events = List.of("org.bukkit.event.block.BlockBreakEvent", "a.CustomEvent");
        var a = AutoTestPlan.build(AutoTestPlan.Level.FUZZ, commands, events, 42);
        assertEquals(a, AutoTestPlan.build(AutoTestPlan.Level.FUZZ, commands, events, 42));
        assertNotEquals(a.steps(), AutoTestPlan.build(AutoTestPlan.Level.FUZZ, commands, events, 43).steps());
        assertTrue(a.steps().stream().noneMatch(s -> s.value().startsWith("stop")));
        var functional = AutoTestPlan.build(AutoTestPlan.Level.FUNCTIONAL, commands, events, 1);
        assertTrue(functional.steps().stream().anyMatch(s -> s.id().equals("functional:event:BlockBreakEvent")));
        assertTrue(functional.untested().stream().anyMatch(u -> u.contains("CustomEvent")));
    }

    @Test
    void suiteParsesAndPointsAtTheBadLine() {
        String ok = """
                suite: shop-test
                target: MyShop
                bots: 2
                setup:
                  - grant: ["myshop.use"]
                  - give: {item: DIAMOND, amount: 10}
                steps:
                  - command: "shop sell"
                  - gui_click: {slot: 11}
                  - wait_ticks: 20
                assert:
                  - inventory: {item: DIAMOND, equals: 0}
                  - chat_matches: "(?i)sold"
                  - no_new_exceptions: true
                teardown:
                  - revoke_all: true
                """;
        Suite suite = Suite.parse(ok);
        assertEquals(3, suite.steps().size());
        assertEquals(3, suite.checks().size());
        var wrongStep = assertThrows(Yml.Error.class, () -> Suite.parse(ok.replace("wait_ticks", "wiat_ticks")));
        assertTrue(wrongStep.getMessage().startsWith("dòng 10"), wrongStep.getMessage());
        var syntax = assertThrows(Yml.Error.class, () -> Suite.parse("suite: a\ntarget: [\n"));
        assertTrue(syntax.getMessage().startsWith("dòng"));
    }

    @Test
    void resultsAndXml() {
        TestResult r = new TestResult();
        r.name = "a<b";
        r.steps.add(new TestResult.StepResult("one", false, "x\u0001 <y>", 5));
        r.conclude(false);
        r.compareWith(List.of("two"));
        assertEquals("FAIL", r.verdict);
        assertEquals(List.of("one"), r.newFailures);
        assertEquals(List.of("two"), r.fixed);
        String xml = JUnitXml.write(r);
        assertTrue(xml.contains("a&lt;b") && xml.contains("x &lt;y&gt;") && !xml.contains("\u0001"));
        assertTrue(Trend.growing(List.of(10L, 10L, 12L, 14L, 20L, 22L), 3));
        assertFalse(Trend.growing(List.of(10L, 11L, 10L, 11L, 10L, 11L), 3));
    }

    /** Real Node process, real socket. Skipped when the bot dependencies are not installed. */
    @Test
    void nodeProcessTalksToControlServerAndExitsWithIt() throws Exception {
        Path dir = Path.of("verifier-bots").toAbsolutePath();
        if (!Files.isDirectory(dir)) dir = Path.of("../verifier-bots").toAbsolutePath().normalize();
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(dir.resolve("node_modules/mineflayer")));
        ControlServer server = new ControlServer(e -> {});
        ProcessBuilder builder = new ProcessBuilder("node", "bot.js").directory(dir.toFile()).inheritIO();
        builder.environment().putAll(Map.of("PV_PORT", String.valueOf(server.port()), "PV_TOKEN", server.token(),
                "PV_SERVER_PORT", "1", "PV_VERSION", "1.21.11"));
        Process process = builder.start();
        try {
            server.ready().get(20, java.util.concurrent.TimeUnit.SECONDS);
            var message = new com.google.gson.JsonObject();
            message.addProperty("type", "window");
            message.addProperty("bot", "nobody");
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> server.request(message, 5000).get());
            assertTrue(failure.getCause().getMessage().contains("nobody"), failure.getCause().getMessage());
            server.close();
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "no orphan process");
        } finally {
            process.destroyForcibly();
        }
    }
}
