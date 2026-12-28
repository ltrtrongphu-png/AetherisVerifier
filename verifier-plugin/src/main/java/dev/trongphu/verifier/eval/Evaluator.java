package dev.trongphu.verifier.eval;

import dev.trongphu.verifier.model.Entry.Evidence;
import dev.trongphu.verifier.model.Entry.Trial;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Trial-based confusion matrix. One labelled window is one sample, so "no flag" is countable
 * (FN for a cheat trial, TN for a legit trial). Flag counts alone cannot give FN or TN.
 * Bot trials (scenario starting with "bot:") are reported separately from human trials.
 */
public final class Evaluator {
    public static final String LEGIT = "legit";
    public static final String BOT_PREFIX = "bot:";

    private final Map<String, List<String>> categories;
    private final long graceMillis;
    private final long minTrialMillis;
    private final int minSamples;

    public Evaluator(Map<String, List<String>> categories, long graceMillis, long minTrialMillis) {
        this(categories, graceMillis, minTrialMillis, 30);
    }

    public Evaluator(Map<String, List<String>> categories, long graceMillis, long minTrialMillis, int minSamples) {
        this.categories = categories;
        this.graceMillis = graceMillis;
        this.minTrialMillis = minTrialMillis;
        this.minSamples = minSamples;
    }

    public static final class Matrix {
        public int tp, fp, fn, tn;
        public Double precision, recall, falsePositiveRate, f1;
        public Stats.Interval precisionCi, recallCi, falsePositiveRateCi;

        private void add(boolean cheat, boolean flagged) {
            if (cheat) { if (flagged) tp++; else fn++; }
            else { if (flagged) fp++; else tn++; }
        }

        private void finish() {
            precision = Stats.ratio(tp, tp + fp);
            recall = Stats.ratio(tp, tp + fn);
            falsePositiveRate = Stats.ratio(fp, fp + tn);
            f1 = Stats.f1(precision, recall);
            precisionCi = Stats.wilson(tp, tp + fp);
            recallCi = Stats.wilson(tp, tp + fn);
            falsePositiveRateCi = Stats.wilson(fp, fp + tn);
        }
    }

    /** Milliseconds from the start of a flagged cheat trial to its first matching flag. */
    public record FirstFlag(int samples, Long medianMillis, Long meanMillis) {}

    public record Result(Matrix overall, Matrix overallWithoutSuspects, Matrix humans, Matrix bots,
                         Map<String, Matrix> byCategory, Map<String, Matrix> byCheck, Map<String, Matrix> byScenario,
                         int trials, int skippedShortTrials, int offCategoryFlags,
                         FirstFlag firstFlag, List<String> warnings) {
        public int cheatTrials() { return overall.tp + overall.fn; }
        public int legitTrials() { return overall.fp + overall.tn; }
    }

    /** True when the check name belongs to the cheat category (configured keywords, else the category name). */
    public boolean relevant(String category, String check) {
        String name = normalize(check);
        for (String keyword : categories.getOrDefault(category, List.of(category))) {
            if (name.contains(normalize(keyword))) return true;
        }
        return false;
    }

    /** A category declared by the AntiCheat wins; guessing by check name is the fallback. */
    private boolean relevant(String category, Evidence e) {
        if (e.category() != null && !e.category().isEmpty()) return normalize(e.category()).equals(normalize(category));
        return relevant(category, e.check());
    }

    private static String normalize(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    public Result evaluate(List<Trial> trials, List<Evidence> evidence) {
        Matrix overall = new Matrix(), clean = new Matrix(), humans = new Matrix(), bots = new Matrix();
        Map<String, Matrix> byCategory = new TreeMap<>();
        Map<String, Matrix> byCheck = new LinkedHashMap<>();
        Map<String, Matrix> byScenario = new TreeMap<>();
        Set<String> checks = new TreeSet<>();
        Map<String, List<Evidence>> byPlayer = new HashMap<>();
        for (Evidence e : evidence) {
            checks.add(e.check());
            byPlayer.computeIfAbsent(e.playerId(), k -> new ArrayList<>()).add(e);
        }

        List<Long> firstFlags = new ArrayList<>();
        int used = 0, skipped = 0, offCategory = 0;
        for (Trial trial : trials) {
            if (trial.end() - trial.start() < minTrialMillis) { skipped++; continue; }
            used++;
            boolean cheat = !trial.label().equals(LEGIT);
            String category = cheat ? trial.label().substring(trial.label().indexOf(':') + 1) : null;
            List<Evidence> inWindow = new ArrayList<>();
            for (Evidence e : byPlayer.getOrDefault(trial.playerId(), List.of())) {
                if (e.time() >= trial.start() && e.time() <= trial.end() + graceMillis) inWindow.add(e);
            }
            boolean flagged = false, cleanFlagged = false, suspectOnly = false;
            long first = Long.MAX_VALUE;
            for (Evidence e : inWindow) {
                if (cheat && !relevant(category, e)) { offCategory++; continue; }
                flagged = true;
                first = Math.min(first, e.time() - trial.start());
                if (e.suspectFalsePositive()) suspectOnly = true; else cleanFlagged = true;
            }
            overall.add(cheat, flagged);
            String scenario = trial.scenario() == null ? "" : trial.scenario();
            (scenario.startsWith(BOT_PREFIX) ? bots : humans).add(cheat, flagged);
            if (!scenario.isEmpty()) byScenario.computeIfAbsent(scenario, k -> new Matrix()).add(cheat, flagged);
            // A trial whose only flags were taken under lag says nothing either way.
            if (cleanFlagged || !suspectOnly) clean.add(cheat, cleanFlagged);
            if (cheat) {
                byCategory.computeIfAbsent(category, k -> new Matrix()).add(true, flagged);
                if (flagged) firstFlags.add(first);
            }
            for (String check : checks) {
                boolean hit = false, belongs = !cheat || relevant(category, check);
                for (Evidence e : inWindow) {
                    if (!e.check().equals(check)) continue;
                    if (cheat && relevant(category, e)) belongs = true;
                    hit = true;
                }
                if (belongs) byCheck.computeIfAbsent(check, k -> new Matrix()).add(cheat, hit);
            }
        }
        overall.finish();
        clean.finish();
        humans.finish();
        bots.finish();
        byCategory.values().forEach(Matrix::finish);
        byCheck.values().forEach(Matrix::finish);
        byScenario.values().forEach(Matrix::finish);

        List<String> warnings = new ArrayList<>();
        int legitN = overall.fp + overall.tn;
        if (byCategory.isEmpty()) warnings.add("Chưa có mẫu cheat");
        byCategory.forEach((category, matrix) -> {
            int samples = matrix.tp + matrix.fn;
            if (samples < minSamples) {
                warnings.add("Ít mẫu cheat " + category + ": " + samples + "/" + minSamples);
            }
        });
        if (legitN < minSamples) warnings.add("Ít mẫu legit: " + legitN + "/" + minSamples);

        Collections.sort(firstFlags);
        FirstFlag timing = firstFlags.isEmpty() ? new FirstFlag(0, null, null)
                : new FirstFlag(firstFlags.size(), median(firstFlags),
                        Math.round(firstFlags.stream().mapToLong(Long::longValue).average().orElse(0)));
        return new Result(overall, clean, humans, bots, byCategory, byCheck, byScenario, used, skipped, offCategory,
                timing, warnings);
    }

    private static long median(List<Long> sorted) {
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }
}
