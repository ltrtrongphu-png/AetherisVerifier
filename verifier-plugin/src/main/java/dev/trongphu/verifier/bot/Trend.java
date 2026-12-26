package dev.trongphu.verifier.bot;

import java.util.List;

public final class Trend {
    private Trend() {}

    /** True when the last third averages at least 20% (and minDelta) above the first third. A hint only. */
    public static boolean growing(List<Long> values, long minDelta) {
        if (values.size() < 6) return false;
        int third = values.size() / 3;
        double first = values.subList(0, third).stream().mapToLong(Long::longValue).average().orElse(0);
        double last = values.subList(values.size() - third, values.size()).stream().mapToLong(Long::longValue)
                .average().orElse(0);
        return last - first >= minDelta && last >= first * 1.2;
    }
}
