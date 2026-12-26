package dev.trongphu.verifier.report;

import java.util.List;

public final class Csv {
    private Csv() {}

    /** Text that a spreadsheet would read as a formula gets a leading apostrophe. Numbers are left alone. */
    public static String cell(Object value) {
        if (value == null) return "";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        String s = value.toString();
        if (!s.isEmpty() && "=+-@\t\r\n".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    public static void row(StringBuilder out, List<?> values) {
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(',');
            out.append(cell(values.get(i)));
        }
        out.append("\r\n");
    }
}
