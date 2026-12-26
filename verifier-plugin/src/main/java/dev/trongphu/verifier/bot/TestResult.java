package dev.trongphu.verifier.bot;

import java.util.ArrayList;
import java.util.List;

public final class TestResult {
    public record StepResult(String id, boolean passed, String detail, long millis) {}

    public String name;
    public String level;
    public long seed;
    public long started = System.currentTimeMillis();
    public String verdict;
    public String rerun;
    public String note = "PASS chỉ nghĩa là các kịch bản đã chạy không phát hiện lỗi.";
    public final List<StepResult> steps = new ArrayList<>();
    public final List<String> suspicions = new ArrayList<>();
    public final List<String> untested = new ArrayList<>();
    public String coverage = "";
    public List<String> newFailures = List.of();
    public List<String> fixed = List.of();

    public List<String> failedIds() { return steps.stream().filter(s -> !s.passed()).map(StepResult::id).toList(); }

    public void conclude(boolean dataLost) {
        verdict = !failedIds().isEmpty() ? "FAIL" : steps.isEmpty() || dataLost ? "KHÔNG ĐỦ DỮ LIỆU"
                : !suspicions.isEmpty() ? "WARN" : "PASS";
    }

    public void compareWith(List<String> previousFailures) {
        List<String> now = failedIds();
        newFailures = now.stream().filter(f -> !previousFailures.contains(f)).toList();
        fixed = previousFailures.stream().filter(f -> !now.contains(f)).toList();
    }
}
