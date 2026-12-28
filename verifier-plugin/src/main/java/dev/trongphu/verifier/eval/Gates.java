package dev.trongphu.verifier.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * CI thresholds. A negative limit switches a gate off. A gate that is on but cannot be measured is
 * INSUFFICIENT, never PASS.
 */
public record Gates(double maxFprUpperCi, double minRecall, double maxP99HandlerMicros, double maxMsptDelta) {
    public static final Gates OFF = new Gates(-1, -1, -1, -1);

    public record Check(String gate, String limit, String actual, Comparator.Verdict verdict) {}

    public record Outcome(Comparator.Verdict verdict, List<Check> checks) {}

    /** p99Nanos 0 and MSPT below 0 mean "not measured". */
    public Outcome evaluate(Evaluator.Matrix accuracy, long p99Nanos, double baselineMspt, double meanMspt,
                            boolean complete) {
        return evaluate(accuracy, p99Nanos, baselineMspt, meanMspt, complete, true);
    }

    /** Accuracy thresholds require both labelled classes to meet the evaluator's sample minimum. */
    public Outcome evaluate(Evaluator.Matrix accuracy, long p99Nanos, double baselineMspt, double meanMspt,
                            boolean complete, boolean accuracySamplesSufficient) {
        List<Check> checks = new ArrayList<>();
        boolean accuracyGatesEnabled = maxFprUpperCi >= 0 || minRecall >= 0;
        if (accuracyGatesEnabled && !accuracySamplesSufficient) {
            checks.add(new Check("accuracy-samples", "đủ mẫu cheat theo loại và legit", "dưới ngưỡng",
                    Comparator.Verdict.INSUFFICIENT));
        } else {
            if (maxFprUpperCi >= 0) {
                Stats.Interval ci = accuracy.falsePositiveRateCi;
                add(checks, "max-fpr-upper-ci", maxFprUpperCi, ci == null ? null : ci.high(), false);
            }
            if (minRecall >= 0) add(checks, "min-recall", minRecall, accuracy.recall, true);
        }
        if (maxP99HandlerMicros >= 0) {
            add(checks, "max-p99-handler-us", maxP99HandlerMicros, p99Nanos <= 0 ? null : p99Nanos / 1000.0, false);
        }
        if (maxMsptDelta >= 0) {
            add(checks, "max-mspt-delta", maxMsptDelta,
                    baselineMspt < 0 || meanMspt < 0 ? null : meanMspt - baselineMspt, false);
        }
        if (!complete) {
            checks.add(new Check("data-complete", "không rớt", "thiếu dữ liệu", Comparator.Verdict.INSUFFICIENT));
        }
        return new Outcome(Comparator.overall(checks.stream().map(Check::verdict).toList()), checks);
    }

    private static void add(List<Check> checks, String name, double limit, Double actual, boolean atLeast) {
        Comparator.Verdict v = actual == null ? Comparator.Verdict.INSUFFICIENT
                : (atLeast ? actual >= limit - 1e-9 : actual <= limit + 1e-9)
                ? Comparator.Verdict.PASS : Comparator.Verdict.FAIL;
        checks.add(new Check(name, (atLeast ? ">= " : "<= ") + num(limit),
                actual == null ? "n/a" : num(actual), v));
    }

    private static String num(double d) { return String.format(Locale.ROOT, "%.4f", d); }
}
