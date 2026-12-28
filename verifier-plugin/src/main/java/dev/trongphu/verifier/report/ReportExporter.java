package dev.trongphu.verifier.report;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.trongphu.verifier.eval.Comparator;
import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.eval.Gates;
import dev.trongphu.verifier.eval.Latency;
import dev.trongphu.verifier.model.Entry;
import dev.trongphu.verifier.perf.PerfSampler;
import dev.trongphu.verifier.storage.Repository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class ReportExporter {
    public static final int SCHEMA_VERSION = 3;

    private final Gson gson = new GsonBuilder().serializeNulls().serializeSpecialFloatingPointValues().create();
    private final Repository repository;
    private final Evaluator evaluator;
    private final Path directory;
    private final Comparator.Thresholds thresholds;

    private Gates gates = Gates.OFF;

    public ReportExporter gates(Gates next) {
        this.gates = next;
        return this;
    }

    /** CI result of one session, also used by /verify bench. */
    public record Bench(String sessionId, Gates.Outcome gates, long handlerP99Nanos, double baselineMspt,
                        double meanMspt, List<Latency> latency, Repository.Meta meta) {}

    public Bench bench(String sessionId) throws SQLException {
        var s = require(sessionId);
        var accuracy = evaluator.evaluate(repository.trials(sessionId), repository.evidence(sessionId));
        var meta = repository.meta(sessionId);
        var outcome = gates.evaluate(accuracy.overall(), meta.handlerP99Nanos(), meta.baselineMspt(),
                meta.meanMspt(), "completed".equals(s.status()) && s.dropped() == 0 && s.writeErrors() == 0,
                accuracy.warnings().isEmpty());
        return new Bench(sessionId, outcome, meta.handlerP99Nanos(), meta.baselineMspt(), meta.meanMspt(),
                Latency.of(repository.reactions(sessionId)), meta);
    }

    public record Conclusion(Comparator.Verdict verdict, String text, List<String> reasons, int trials,
                             List<String> confidence) {}

    public ReportExporter(Repository repository, Evaluator evaluator, Path directory) {
        this(repository, evaluator, directory, Comparator.Thresholds.defaults());
    }

    public ReportExporter(Repository repository, Evaluator evaluator, Path directory,
                          Comparator.Thresholds thresholds) {
        this.repository = repository;
        this.evaluator = evaluator;
        this.directory = directory;
        this.thresholds = thresholds;
    }

    public List<Path> export(String sessionId, boolean json, boolean html, String liveStatsJson,
                             List<Entry.Trial> openTrials) throws SQLException, IOException {
        Set<String> formats = new java.util.LinkedHashSet<>();
        if (json) formats.add("json");
        if (html) formats.add("html");
        return export(sessionId, formats, liveStatsJson, openTrials);
    }

    /** formats: json, html, csv, junit. */
    public List<Path> export(String sessionId, Set<String> formats, String liveStatsJson,
                             List<Entry.Trial> openTrials) throws SQLException, IOException {
        Repository.SessionRow session = require(sessionId);
        var evidence = repository.evidence(sessionId);
        var trials = new ArrayList<>(repository.trials(sessionId));
        trials.addAll(openTrials);
        var accuracy = evaluator.evaluate(trials, evidence);
        var errors = repository.errorGroups(sessionId);
        var samples = repository.perfSamples(sessionId);
        String stats = liveStatsJson != null ? liveStatsJson : session.statsJson();
        var meta = repository.meta(sessionId);
        var outcome = gates.evaluate(accuracy.overall(), meta.handlerP99Nanos(), meta.baselineMspt(),
                meta.meanMspt(), "completed".equals(session.status())
                        && session.dropped() == 0 && session.writeErrors() == 0,
                accuracy.warnings().isEmpty());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schemaVersion", SCHEMA_VERSION);
        report.put("sessionId", session.id());
        report.put("plugin", session.plugin());
        report.put("targetVersion", session.targetVersion());
        report.put("jarSha256", session.jarSha256());
        report.put("status", session.status());
        report.put("started", session.started());
        report.put("ended", session.ended());
        report.put("generated", System.currentTimeMillis());
        report.put("dropped", session.dropped());
        report.put("writeErrors", session.writeErrors());
        report.put("conclusion", conclude(session, accuracy, errors.size(), stats, outcome));
        report.put("accuracy", accuracy);
        report.put("listeners", stats == null ? List.of() : JsonParser.parseString(stats));
        report.put("perfSamples", samples);
        report.put("spikes", PerfSampler.spikes(samples, 3, 1_000_000));
        report.put("errorGroups", errors);
        report.put("staticScan", session.scanJson() == null ? null : JsonParser.parseString(session.scanJson()));
        report.put("trials", trials);
        report.put("actions", repository.actions(sessionId));
        report.put("failures", repository.failures(sessionId));
        report.put("evidence", evidence);
        var reactions = repository.reactions(sessionId);
        var findings = repository.findings(sessionId);
        report.put("profiles", meta.profiles() == null || meta.profiles().isEmpty()
                ? List.of() : List.of(meta.profiles().split(",")));
        report.put("metrics", meta);
        report.put("latency", Latency.of(reactions));
        report.put("reactions", reactions);
        // cheat / exploit windows nobody reacted to: candidates for a bypass or a desync
        report.put("unanswered", trials.stream().filter(t -> !t.label().equals(Evaluator.LEGIT)
                && evidence.stream().noneMatch(e -> e.playerId().equals(t.playerId()) && e.time() >= t.start()
                && e.time() <= t.end() + 1000)
                && reactions.stream().noneMatch(r -> ("causal".equals(r.attribution()) || "reported".equals(r.attribution()))
                && r.playerId().equals(t.playerId()) && r.time() >= t.start()
                && r.time() <= t.end() + 1000)).toList());
        report.put("findings", findings);
        report.put("gates", outcome);

        Files.createDirectories(directory);
        String base = "report-" + safe(session.plugin()) + "-" + safe(session.id());
        String data = gson.toJson(report);
        List<Path> written = new ArrayList<>();
        if (formats.contains("json")) {
            written.add(Files.writeString(directory.resolve(base + ".json"), data, StandardCharsets.UTF_8));
        }
        if (formats.contains("html")) {
            written.add(Files.writeString(directory.resolve(base + ".html"), html(data), StandardCharsets.UTF_8));
        }
        if (formats.contains("csv")) {
            written.add(Files.writeString(directory.resolve(base + ".csv"), csv(evidence), StandardCharsets.UTF_8));
        }
        if (formats.contains("junit")) {
            written.add(Files.writeString(directory.resolve(base + ".xml"), junit(session.plugin(), outcome, findings),
                    StandardCharsets.UTF_8));
        }
        return written;
    }

    /** One test case per gate and probe finding. INSUFFICIENT is reported as skipped, so CI shows it. */
    static String junit(String plugin, Gates.Outcome outcome, List<Entry.Finding> findings) {
        StringBuilder cases = new StringBuilder();
        int tests = 0, failures = 0, skipped = 0;
        List<String[]> rows = new ArrayList<>();
        outcome.checks().forEach(c -> rows.add(new String[] {"gate", c.gate(), c.verdict().name(),
                c.actual() + " (" + c.limit() + ")"}));
        findings.forEach(f -> rows.add(new String[] {f.probe(), f.title(), f.status(), f.detail()}));
        for (String[] r : rows) {
            tests++;
            cases.append("  <testcase classname=\"").append(xml(r[0])).append("\" name=\"").append(xml(r[1]))
                    .append("\">");
            if (r[2].equals("FAIL")) {
                failures++;
                cases.append("<failure message=\"").append(xml(r[3])).append("\"/>");
            } else if (r[2].equals("INSUFFICIENT")) {
                skipped++;
                cases.append("<skipped message=\"").append(xml(r[3])).append("\"/>");
            } else cases.append("<system-out>").append(xml(r[3])).append("</system-out>");
            cases.append("</testcase>\n");
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"" + xml(plugin) + "\" tests=\"" + tests
                + "\" failures=\"" + failures + "\" skipped=\"" + skipped + "\">\n" + cases + "</testsuite>\n";
    }

    private static String xml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "?");
    }

    private Repository.SessionRow require(String id) throws SQLException {
        Repository.SessionRow session = repository.session(id);
        if (session == null) throw new IllegalArgumentException(id);
        return session;
    }

    private Conclusion conclude(Repository.SessionRow s, Evaluator.Result a, int errorGroups, String stats,
                                Gates.Outcome gateOutcome) {
        List<String> reasons = new ArrayList<>();
        List<Comparator.Verdict> verdicts = new ArrayList<>();
        verdicts.add(Comparator.Verdict.PASS);
        boolean probeEvidence = false;
        try {
            for (Entry.Finding f : repository.findings(s.id())) {
                if (f.status().equals("PASS") || f.status().equals("WARN") || f.status().equals("FAIL")) {
                    probeEvidence = true;
                }
                if (f.status().equals("FAIL") || f.status().equals("WARN")
                        || f.status().equals("INSUFFICIENT")) {
                    verdicts.add(Comparator.Verdict.valueOf(f.status()));
                    reasons.add(f.probe() + ": " + f.title());
                }
            }
        } catch (SQLException e) {
            verdicts.add(Comparator.Verdict.INSUFFICIENT);
            reasons.add("Không đọc được kết quả probe");
        }
        if (errorGroups > 0) {
            verdicts.add(Comparator.Verdict.FAIL);
            reasons.add(errorGroups + " nhóm exception");
        }
        if (s.dropped() > 0 || s.writeErrors() > 0 || !"completed".equals(s.status())) {
            verdicts.add(Comparator.Verdict.INSUFFICIENT);
            reasons.add("Dữ liệu không đầy đủ (rớt " + s.dropped() + ", lỗi ghi " + s.writeErrors()
                    + ", trạng thái " + s.status() + ")");
        }
        boolean measured = stats != null && JsonParser.parseString(stats).getAsJsonArray().size() > 0;
        if (!probeEvidence && a.trials() == 0) {
            verdicts.add(Comparator.Verdict.INSUFFICIENT);
            reasons.add(measured
                    ? "Chỉ có số liệu thời gian listener; chưa có probe chức năng hoặc lượt gắn nhãn hoàn chỉnh"
                    : "Chưa có probe chức năng hoặc lượt gắn nhãn hoàn chỉnh");
        }
        if (a.skippedShortTrials() > 0) {
            verdicts.add(Comparator.Verdict.INSUFFICIENT);
            reasons.add("Bỏ qua " + a.skippedShortTrials() + " lượt gắn nhãn quá ngắn; không đủ dữ liệu đánh giá");
        }
        if (a.trials() > 0 && !a.warnings().isEmpty()) {
            verdicts.add(Comparator.Verdict.INSUFFICIENT);
            reasons.addAll(a.warnings());
        }
        if (a.overall().fp > 0) {
            verdicts.add(Comparator.Verdict.WARN);
            reasons.add("Có " + a.overall().fp + " mẫu legit bị flag");
        }
        if (a.overall().fn > 0) {
            verdicts.add(Comparator.Verdict.WARN);
            reasons.add("Bỏ sót " + a.overall().fn + " mẫu cheat");
        }
        if (gateOutcome != null) {
            for (Gates.Check check : gateOutcome.checks()) {
                if (check.verdict() != Comparator.Verdict.PASS) {
                    verdicts.add(check.verdict());
                    reasons.add("Gate " + check.gate() + ": " + check.actual() + " (" + check.limit() + ")");
                }
            }
        }
        if (reasons.isEmpty()) reasons.add("Các phần đã đo không phát hiện lỗi");
        Comparator.Verdict verdict = Comparator.overall(verdicts);
        List<String> confidence = List.of(
                "Precision " + ci(a.overall().precision, a.overall().precisionCi),
                "Recall " + ci(a.overall().recall, a.overall().recallCi),
                "FPR " + ci(a.overall().falsePositiveRate, a.overall().falsePositiveRateCi));
        return new Conclusion(verdict, verdict.text(), reasons, a.trials(), confidence);
    }

    private static String ci(Double value, dev.trongphu.verifier.eval.Stats.Interval i) {
        if (value == null || i == null) return "n/a";
        return String.format(Locale.ROOT, "%.1f%% (95%%: %.1f–%.1f%%)", value * 100, i.low() * 100, i.high() * 100);
    }

    /** Short text for a webhook. No IPs, no player data. */
    public String summaryLine(String sessionId) throws SQLException {
        var s = require(sessionId);
        var a = evaluator.evaluate(repository.trials(sessionId), repository.evidence(sessionId));
        var meta = repository.meta(sessionId);
        var outcome = gates.evaluate(a.overall(), meta.handlerP99Nanos(), meta.baselineMspt(),
                meta.meanMspt(), "completed".equals(s.status()) && s.dropped() == 0 && s.writeErrors() == 0,
                a.warnings().isEmpty());
        Conclusion c = conclude(s, a, repository.errorGroups(sessionId).size(), s.statsJson(), outcome);
        return "PluginVerifier: **" + c.text() + "** " + s.plugin() + " " + (s.targetVersion() == null ? "" : s.targetVersion())
                + " (phiên " + s.id() + ")\n" + String.join("; ", c.reasons())
                + "\nMẫu: " + a.trials() + " · " + String.join(" · ", c.confidence());
    }

    public Comparator.Summary summary(String sessionId) throws SQLException {
        var s = require(sessionId);
        Map<String, Comparator.Perf> listeners = new LinkedHashMap<>();
        if (s.statsJson() != null) {
            for (JsonElement element : JsonParser.parseString(s.statsJson()).getAsJsonArray()) {
                JsonObject o = element.getAsJsonObject();
                String key = o.get("listener").getAsString() + "|" + o.get("event").getAsString();
                Comparator.Perf next = new Comparator.Perf(o.get("calls").getAsLong(), o.get("p99Nanos").getAsLong());
                // Two methods of one listener can share an event: keep the slower one.
                listeners.merge(key, next, (x, y) -> new Comparator.Perf(x.calls() + y.calls(),
                        Math.max(x.p99Nanos(), y.p99Nanos())));
            }
        }
        Map<String, Long> errors = new LinkedHashMap<>();
        long last = s.ended() > 0 ? s.ended() : System.currentTimeMillis();
        for (var g : repository.errorGroups(sessionId)) {
            errors.put(g.fingerprint() + " " + g.type(), g.count());
        }
        var accuracy = evaluator.evaluate(repository.trials(sessionId), repository.evidence(sessionId));
        return new Comparator.Summary(sessionId, (last - s.started()) / 60_000.0, listeners, errors, accuracy.overall(),
                s.dropped(), s.writeErrors(), "interrupted".equals(s.status()));
    }

    public Comparator.Thresholds thresholds() { return thresholds; }

    private static String csv(List<Entry.Evidence> evidence) {
        StringBuilder out = new StringBuilder();
        Csv.row(out, List.of("time", "tick", "player", "playerId", "check", "category", "vl", "detail", "source",
                "cancelled", "ping", "tps", "mspt", "suspect", "reason", "context", "flagId"));
        for (var e : evidence) {
            Csv.row(out, java.util.Arrays.asList(e.time(), e.tick(), e.playerName(), e.playerId(), e.check(),
                    e.category(), e.vl(), e.detail(), e.source(), e.cancelled(), e.ping(), e.tps(), e.mspt(),
                    e.suspectFalsePositive(), e.suspectReason(), e.context(), e.flagId()));
        }
        return out.toString();
    }

    private static String safe(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_"); }

    /** Data is embedded with every '<' escaped, and the page only uses textContent, so names cannot inject HTML. */
    private String html(String data) throws IOException {
        try (InputStream in = ReportExporter.class.getResourceAsStream("/report.html")) {
            if (in == null) throw new IOException("report.html missing from jar");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__DATA__", data.replace("<", "\\u003c"));
        }
    }
}
