package dev.trongphu.verifier.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Old vs new session. Pure Java. Missing data is INSUFFICIENT and never counts as PASS. */
public final class Comparator {
    public enum Verdict {
        PASS("PASS"), WARN("WARN"), FAIL("FAIL"), INSUFFICIENT("KHÔNG ĐỦ DỮ LIỆU");

        private final String text;

        Verdict(String text) { this.text = text; }

        public String text() { return text; }
    }

    public record Thresholds(double warnP99Percent, double warnP99Millis, double failP99Percent, double failP99Millis,
                             double warnRecallDrop, double failRecallDrop, double warnFprRise, double failFprRise,
                             long minCalls, int minSamples) {
        public static Thresholds defaults() { return new Thresholds(20, 0.5, 50, 1, 0.05, 0.10, 0.02, 0.05, 100, 30); }
    }

    public record Perf(long calls, long p99Nanos) {}

    /** Everything needed from one session. listeners is keyed by "listener|event", errors by fingerprint. */
    public record Summary(String id, double minutes, Map<String, Perf> listeners, Map<String, Long> errors,
                          Evaluator.Matrix accuracy, long dropped, long writeErrors, boolean interrupted) {}

    public record Item(String metric, String before, String after, Verdict verdict, String note) {}

    public record Comparison(String before, String after, Verdict verdict, List<Item> items) {}

    private Comparator() {}

    public static Comparison compare(Summary a, Summary b, Thresholds t) {
        List<Item> items = new ArrayList<>();
        performance(a, b, t, items);
        accuracy(a.accuracy(), b.accuracy(), t, items);
        errors(a, b, items);
        quality(a, items);
        quality(b, items);
        return new Comparison(a.id(), b.id(), overall(items.stream().map(Item::verdict).toList()), items);
    }

    /** FAIL beats INSUFFICIENT beats WARN beats PASS; an empty list is INSUFFICIENT. */
    public static Verdict overall(List<Verdict> verdicts) {
        if (verdicts.isEmpty()) return Verdict.INSUFFICIENT;
        if (verdicts.contains(Verdict.FAIL)) return Verdict.FAIL;
        if (verdicts.contains(Verdict.INSUFFICIENT)) return Verdict.INSUFFICIENT;
        return verdicts.contains(Verdict.WARN) ? Verdict.WARN : Verdict.PASS;
    }

    private static void performance(Summary a, Summary b, Thresholds t, List<Item> items) {
        int compared = 0;
        for (var entry : b.listeners().entrySet()) {
            Perf before = a.listeners().get(entry.getKey()), after = entry.getValue();
            if (before == null || before.calls() < t.minCalls() || after.calls() < t.minCalls()) continue;
            compared++;
            double deltaMillis = (after.p99Nanos() - before.p99Nanos()) / 1e6;
            double percent = before.p99Nanos() == 0 ? 0 : 100.0 * (after.p99Nanos() - before.p99Nanos()) / before.p99Nanos();
            Verdict verdict = percent > t.failP99Percent() && deltaMillis > t.failP99Millis() ? Verdict.FAIL
                    : percent > t.warnP99Percent() && deltaMillis > t.warnP99Millis() ? Verdict.WARN : Verdict.PASS;
            items.add(new Item("p99 " + entry.getKey(), millis(before.p99Nanos()), millis(after.p99Nanos()), verdict,
                    String.format(java.util.Locale.ROOT, "%+.1f%%", percent)));
        }
        if (compared == 0 && !(a.listeners().isEmpty() && b.listeners().isEmpty())) {
            items.add(new Item("p99 listener", "-", "-", Verdict.INSUFFICIENT,
                    "Không listener nào đủ " + t.minCalls() + " lần gọi ở cả hai phiên"));
        }
    }

    private static void accuracy(Evaluator.Matrix a, Evaluator.Matrix b, Thresholds t, List<Item> items) {
        int na = a.tp + a.fp + a.fn + a.tn, nb = b.tp + b.fp + b.fn + b.tn;
        if (na == 0 && nb == 0) return; // neither session tested accuracy (not an AntiCheat)
        rate("Recall", a.recall, b.recall, a.tp + a.fn, b.tp + b.fn, t.minSamples(), -1,
                t.warnRecallDrop(), t.failRecallDrop(), items);
        rate("False positive rate", a.falsePositiveRate, b.falsePositiveRate, a.fp + a.tn, b.fp + b.tn,
                t.minSamples(), 1, t.warnFprRise(), t.failFprRise(), items);
    }

    /** direction: +1 when an increase is bad, -1 when a decrease is bad. */
    private static void rate(String name, Double a, Double b, int na, int nb, int min, int direction,
                             double warn, double fail, List<Item> items) {
        if (a == null || b == null || na < min || nb < min) {
            items.add(new Item(name, percent(a), percent(b), Verdict.INSUFFICIENT,
                    "Cần " + min + " mẫu mỗi phiên, có " + na + " và " + nb));
            return;
        }
        double worse = (b - a) * direction;
        Verdict verdict = worse > fail + 1e-9 ? Verdict.FAIL : worse > warn + 1e-9 ? Verdict.WARN : Verdict.PASS;
        items.add(new Item(name, percent(a), percent(b), verdict, "n=" + na + " / " + nb));
    }

    private static void errors(Summary a, Summary b, List<Item> items) {
        boolean clean = true;
        for (var entry : b.errors().entrySet()) {
            Long before = a.errors().get(entry.getKey());
            if (before == null) {
                clean = false;
                items.add(new Item("Exception " + entry.getKey(), "0", String.valueOf(entry.getValue()), Verdict.FAIL,
                        "Nhóm lỗi mới"));
                continue;
            }
            // Frequency per minute, so a longer test is not punished.
            double oldRate = before / Math.max(1, a.minutes()), newRate = entry.getValue() / Math.max(1, b.minutes());
            if (newRate > oldRate * 1.1 + 1e-9) {
                clean = false;
                items.add(new Item("Exception " + entry.getKey(), String.valueOf(before),
                        String.valueOf(entry.getValue()), Verdict.WARN, "Tần suất tăng"));
            }
        }
        if (clean) {
            items.add(new Item("Exception", String.valueOf(a.errors().size()), String.valueOf(b.errors().size()),
                    Verdict.PASS, "Không có nhóm mới hay tăng tần suất"));
        }
    }

    private static void quality(Summary s, List<Item> items) {
        if (s.dropped() > 0 || s.writeErrors() > 0 || s.interrupted()) {
            items.add(new Item("Chất lượng dữ liệu " + s.id(), "-", "-", Verdict.INSUFFICIENT,
                    "rớt=" + s.dropped() + ", lỗi ghi=" + s.writeErrors() + (s.interrupted() ? ", bị gián đoạn" : "")));
        }
    }

    private static String millis(long nanos) { return String.format(java.util.Locale.ROOT, "%.3f ms", nanos / 1e6); }

    private static String percent(Double v) {
        return v == null ? "n/a" : String.format(java.util.Locale.ROOT, "%.1f%%", v * 100);
    }
}
