package dev.trongphu.verifier;

import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.model.ListenerStats;
import dev.trongphu.verifier.pipeline.EventPipeline;
import dev.trongphu.verifier.pipeline.RingBuffer;
import dev.trongphu.verifier.report.ReportExporter;
import dev.trongphu.verifier.scan.StaticScanner;
import dev.trongphu.verifier.storage.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.*;

class CoreTest {
    private static Entry.Evidence flag(String player, String check, long time, boolean suspect) {
        return new Entry.Evidence("s1", time, 0, player, "<img src=x>", check, 1, "</script>", "t", false,
                30, 20, 5, "", suspect, suspect ? "ping 500" : "");
    }

    private static Entry.Trial trial(String player, String label, long start) {
        return new Entry.Trial("s1", player, player, label, start, start + 10_000);
    }

    private static final Evaluator EVALUATOR = new Evaluator(Map.of("fly", List.of("fly", "simulation")), 1000, 3000);

    @Test
    void confusionMatrix() {
        var trials = List.of(trial("a", "cheat:fly", 0), trial("b", "cheat:fly", 0),
                trial("c", "legit", 0), trial("d", "legit", 0), trial("e", "legit", 0),
                new Entry.Trial("s1", "f", "f", "legit", 0, 100));
        var result = EVALUATOR.evaluate(trials, List.of(flag("a", "Simulation", 500, false),
                flag("b", "Reach", 500, false), flag("c", "Reach", 500, false), flag("e", "Reach", 500, true)));
        assertEquals(1, result.overall().tp);
        assertEquals(1, result.overall().fn);
        assertEquals(2, result.overall().fp);
        assertEquals(1, result.overall().tn);
        assertEquals(1, result.overallWithoutSuspects().fp);
        assertEquals(1, result.offCategoryFlags());
        assertEquals(1, result.skippedShortTrials());
        assertEquals(0.5, result.overall().recall);
    }

    @Test
    void zeroAndLowLabelCountsAreAlwaysWarnings() {
        Evaluator evaluator = new Evaluator(Map.of(), 1000, 3000, 2);
        var empty = evaluator.evaluate(List.of(), List.of());
        assertEquals(2, empty.warnings().size());
        var onePerClass = evaluator.evaluate(List.of(trial("a", "cheat:fly", 0), trial("b", "legit", 0)), List.of());
        assertEquals(2, onePerClass.warnings().size());
        var splitCategories = evaluator.evaluate(List.of(trial("f", "cheat:fly", 0),
                trial("s", "cheat:speed", 0), trial("l1", "legit", 0), trial("l2", "legit", 0)), List.of());
        assertTrue(splitCategories.warnings().stream().anyMatch(w -> w.contains("cheat fly: 1/2")));
        assertTrue(splitCategories.warnings().stream().anyMatch(w -> w.contains("cheat speed: 1/2")));
    }

    @Test
    void accuracyGateCannotPassBelowSampleMinimum() {
        Evaluator evaluator = new Evaluator(Map.of(), 1000, 3000, 2);
        var accuracy = evaluator.evaluate(List.of(trial("a", "cheat:fly", 0), trial("b", "legit", 0)),
                List.of(flag("b", "Fly", 500, false)));
        var gates = new dev.trongphu.verifier.eval.Gates(0.0, 0.9, -1, -1);
        var outcome = gates.evaluate(accuracy.overall(), 0, -1, -1, true, accuracy.warnings().isEmpty());
        assertEquals(dev.trongphu.verifier.eval.Comparator.Verdict.INSUFFICIENT, outcome.verdict());
        assertTrue(outcome.checks().stream().anyMatch(c -> c.gate().equals("accuracy-samples")
                && c.verdict() == dev.trongphu.verifier.eval.Comparator.Verdict.INSUFFICIENT));
    }

    @Test
    void insufficientProbePreventsReportPass(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("insufficient.db"))) {
            repository.createSession("s1", "Demo", 1);
            try (EventPipeline pipeline = new EventPipeline(repository, Logger.getGlobal(), 128, 16)) {
                pipeline.publish(trial("cheat", "cheat:fly", 0));
                pipeline.publish(trial("legit", "legit", 0));
                pipeline.publish(new Entry.Finding("s1", 100, "gui", "INSUFFICIENT",
                        "GUI probe not configured", "No test evidence"));
                assertTrue(pipeline.flush(5000));
            }
            repository.setStatus("s1", "completed");
            Evaluator evaluator = new Evaluator(Map.of(), 1000, 3000, 1);
            var files = new ReportExporter(repository, evaluator, dir.resolve("reports"))
                    .export("s1", Set.of("json"), null, List.of());
            String json = Files.readString(files.getFirst());
            assertTrue(json.contains("\"verdict\":\"INSUFFICIENT\""), json);
            assertTrue(json.contains("GUI probe not configured"), json);
        }
    }

    @Test
    void skippedShortAntiCheatTrialPreventsReportPass(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("short-trial.db"))) {
            repository.createSession("s1", "Demo", 1);
            repository.write(List.of(
                    new Entry.Trial("s1", "bot-1", "PV_test", "cheat:fly", 0, 100, "bot:fly", 1),
                    new Entry.Finding("s1", 100, "gui", "PASS", "GUI invariant", "No item duplication")));
            repository.setStatus("s1", "completed");
            var files = new ReportExporter(repository, new Evaluator(Map.of(), 1000, 3000, 1),
                    dir.resolve("reports")).export("s1", Set.of("json"), null, List.of());
            var json = com.google.gson.JsonParser.parseString(Files.readString(files.getFirst())).getAsJsonObject();
            assertEquals("INSUFFICIENT", json.getAsJsonObject("conclusion").get("verdict").getAsString(),
                    "a functional PASS must not hide an attempted but too-short accuracy trial");
        }
    }

    @Test
    void failedPerformanceGateCannotLeaveReportConclusionPass(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("failed-gate.db"))) {
            repository.createSession("s1", "Demo", 1);
            repository.saveMeta("s1", new Repository.Meta("", 10, 12, 1_000_000, 0));
            repository.write(List.of(new Entry.Finding("s1", 100, "gui", "PASS",
                    "GUI invariant", "No item duplication observed")));
            repository.setStatus("s1", "completed");
            var files = new ReportExporter(repository, new Evaluator(Map.of(), 1000, 3000, 1),
                    dir.resolve("reports")).gates(new dev.trongphu.verifier.eval.Gates(-1, -1, 500, -1))
                    .export("s1", Set.of("json"), "[{}]", List.of());
            var json = com.google.gson.JsonParser.parseString(Files.readString(files.getFirst())).getAsJsonObject();
            assertEquals("FAIL", json.getAsJsonObject("gates").get("verdict").getAsString());
            assertEquals("FAIL", json.getAsJsonObject("conclusion").get("verdict").getAsString(),
                    "the top-level conclusion must never contradict an enabled failing gate");
        }
    }

    @Test
    void functionalProbeCanBeConcludedWithoutAntiCheatTrials(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("functional-only.db"))) {
            repository.createSession("s1", "Demo", 1);
            repository.write(List.of(new Entry.Finding("s1", 100, "gui", "PASS",
                    "GUI invariant", "No item duplication observed")));
            repository.setStatus("s1", "completed");
            var files = new ReportExporter(repository, new Evaluator(Map.of(), 1000, 3000, 1),
                    dir.resolve("reports")).export("s1", Set.of("json"), null, List.of());
            var json = com.google.gson.JsonParser.parseString(Files.readString(files.getFirst())).getAsJsonObject();
            assertEquals("PASS", json.getAsJsonObject("conclusion").get("verdict").getAsString(),
                    "anti-cheat sampling is not applicable when only a functional probe was run");
        }
    }

    @Test
    void listenerMetricsWithoutFunctionalEvidenceCannotPass(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("metrics-only.db"))) {
            repository.createSession("s1", "Demo", 1);
            repository.setStatus("s1", "completed");
            var files = new ReportExporter(repository, new Evaluator(Map.of(), 1000, 3000, 1),
                    dir.resolve("reports")).export("s1", Set.of("json"),
                    "[{\"listener\":\"DemoListener\",\"event\":\"PlayerMoveEvent\",\"calls\":100,\"p99Nanos\":1000}]",
                    List.of());
            var json = com.google.gson.JsonParser.parseString(Files.readString(files.getFirst())).getAsJsonObject();
            assertEquals("INSUFFICIENT", json.getAsJsonObject("conclusion").get("verdict").getAsString());
            assertTrue(json.getAsJsonObject("conclusion").getAsJsonArray("reasons").toString()
                    .contains("Chỉ có số liệu thời gian listener"));
        }
    }

    @Test
    void ringBufferKeepsEveryItemFromManyProducers() throws InterruptedException {
        RingBuffer<Integer> ring = new RingBuffer<>(64);
        int producers = 4, each = 5_000;
        List<Thread> threads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            Thread t = new Thread(() -> {
                for (int i = 1; i <= each; i++) while (!ring.offer(i)) Thread.onSpinWait();
            });
            threads.add(t);
            t.start();
        }
        long sum = 0;
        for (int received = 0; received < producers * each; ) {
            Integer value = ring.poll();
            if (value != null) { sum += value; received++; }
        }
        for (Thread t : threads) t.join();
        assertEquals((long) producers * each * (each + 1) / 2, sum);
        assertNull(ring.poll());
    }

    @Test
    void percentilesAreOrdered() {
        ListenerStats stats = new ListenerStats("l", "e", "NORMAL", false);
        for (int i = 1; i <= 1000; i++) stats.record(i * 1000L, false, false);
        var s = stats.snapshot();
        assertTrue(s.p95Nanos() >= 950_000 && s.p95Nanos() <= s.p99Nanos() && s.p99Nanos() <= s.maxNanos());
    }

    @Test
    void databaseRoundTripAndReport(@TempDir Path dir) throws Exception {
        try (Repository repository = new Repository(dir.resolve("v.db"))) {
            repository.createSession("s1", "Demo", 1);
            try (EventPipeline pipeline = new EventPipeline(repository, Logger.getGlobal(), 128, 16)) {
                pipeline.publish(flag("a", "Fly", 500, false));
                pipeline.publish(trial("a", "cheat:fly", 0));
                assertTrue(pipeline.flush(5000));
            }
            assertEquals(1, repository.evidence("s1").size());
            var files = new ReportExporter(repository, EVALUATOR, dir.resolve("reports"))
                    .export("s1", true, true, null, List.of());
            assertEquals(2, files.size());
            String html = Files.readString(files.get(1));
            assertFalse(html.contains("<img src=x>"));
            assertFalse(html.contains("__DATA__"));
        }
    }

    @Test
    void scannerFindsHandlersWithoutLoadingClasses(@TempDir Path dir) throws Exception {
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        w.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "x/L", null, "java/lang/Object", null);
        var m = w.visitMethod(Opcodes.ACC_PUBLIC, "on", "(Lorg/bukkit/event/player/PlayerMoveEvent;)V", null, null);
        var a = m.visitAnnotation("Lorg/bukkit/event/EventHandler;", true);
        a.visitEnum("priority", "Lorg/bukkit/event/EventPriority;", "HIGH");
        a.visit("ignoreCancelled", true);
        a.visitEnd();
        m.visitCode();
        m.visitLdcInsn(1L);
        m.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Thread", "sleep", "(J)V", false);
        m.visitInsn(Opcodes.RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        w.visitEnd();
        Path jar = dir.resolve("demo.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("plugin.yml"));
            out.write("name: Demo\nfolia-supported: true\n".getBytes());
            out.putNextEntry(new ZipEntry("x/L.class"));
            out.write(w.toByteArray());
        }
        var result = new StaticScanner().scan(jar);
        assertTrue(result.foliaSupported());
        assertEquals("HIGH", result.handlers().getFirst().priority());
        assertTrue(result.handlers().getFirst().ignoreCancelled());
        assertEquals("blocking", result.apiUses().getFirst().category);
    }
}
