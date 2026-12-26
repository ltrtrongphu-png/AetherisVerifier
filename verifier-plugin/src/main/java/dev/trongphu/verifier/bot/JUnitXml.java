package dev.trongphu.verifier.bot;

import java.util.Locale;

public final class JUnitXml {
    private JUnitXml() {}

    public static String write(TestResult r) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        double total = r.steps.stream().mapToLong(TestResult.StepResult::millis).sum() / 1000.0;
        out.append(String.format(Locale.ROOT, "<testsuite name=\"%s\" tests=\"%d\" failures=\"%d\" time=\"%.3f\">%n",
                escape(r.name), r.steps.size(), r.failedIds().size(), total));
        for (var s : r.steps) {
            out.append(String.format(Locale.ROOT, "  <testcase classname=\"%s\" name=\"%s\" time=\"%.3f\">",
                    escape(r.name), escape(s.id()), s.millis() / 1000.0));
            if (!s.passed()) out.append("<failure message=\"failed\">").append(escape(s.detail())).append("</failure>");
            out.append("</testcase>\n");
        }
        return out.append("</testsuite>\n").toString();
    }

    static String escape(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().forEach(c -> {
            switch (c) {
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '&' -> out.append("&amp;");
                case '"' -> out.append("&quot;");
                default -> {
                    boolean legal = c == '\t' || c == '\n' || c == '\r' || (c >= 0x20 && c <= 0xD7FF)
                            || (c >= 0xE000 && c <= 0xFFFD) || c >= 0x10000;
                    if (legal) out.appendCodePoint(c);
                }
            }
        });
        return out.toString();
    }
}
