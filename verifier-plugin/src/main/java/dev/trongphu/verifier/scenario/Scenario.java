package dev.trongphu.verifier.scenario;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

public record Scenario(String name, String label, int countdownSeconds, int durationSeconds, int restSeconds,
                       int rounds, String instruction) {
    private static final Pattern LABEL = Pattern.compile("legit|cheat:[a-z0-9_-]{1,32}");

    public static Map<String, Scenario> parse(String text) {
        Map<String, Yml> root = Yml.parse(text).map();
        Yml list = root.get("scenarios");
        if (list == null) throw new Yml.Error(1, "thiếu khoá 'scenarios'");
        Map<String, Scenario> out = new LinkedHashMap<>();
        for (var entry : list.map().entrySet()) {
            Map<String, Yml> v = entry.getValue().map();
            Yml label = v.get("label");
            if (label == null) throw entry.getValue().error("thiếu 'label'");
            if (!LABEL.matcher(label.string()).matches()) throw label.error("label phải là legit hoặc cheat:<loại>");
            out.put(entry.getKey(), new Scenario(entry.getKey(), label.string(),
                    number(v, "countdown-seconds", 5, 0, 60), number(v, "duration-seconds", 20, 1, 3600),
                    number(v, "rest-seconds", 5, 0, 3600), number(v, "rounds", 30, 1, 1000),
                    v.containsKey("instruction") ? v.get("instruction").string() : ""));
        }
        return out;
    }

    private static int number(Map<String, Yml> v, String key, int fallback, int min, int max) {
        return v.containsKey(key) ? v.get(key).integer(min, max) : fallback;
    }
}
