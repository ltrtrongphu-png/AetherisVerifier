package dev.trongphu.verifier.eval;

/** Small-sample statistics. All results are null when the denominator is zero. */
public final class Stats {
    private static final double Z = 1.959963984540054; // 95%

    public record Interval(double low, double high) {}

    private Stats() {}

    public static Double ratio(long a, long b) { return b == 0 ? null : (double) a / b; }

    /** Wilson score interval, 95%. */
    public static Interval wilson(long successes, long n) {
        if (n <= 0) return null;
        double p = (double) successes / n;
        double z2 = Z * Z;
        double denominator = 1 + z2 / n;
        double center = (p + z2 / (2 * n)) / denominator;
        double half = Z * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / denominator;
        return new Interval(Math.max(0, center - half), Math.min(1, center + half));
    }

    public static Double f1(Double precision, Double recall) {
        if (precision == null || recall == null) return null;
        double sum = precision + recall;
        return sum == 0 ? 0.0 : 2 * precision * recall / sum;
    }
}
