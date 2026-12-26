package dev.trongphu.verifier.command;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Parses the free-text tail of a command: positional words and "--name value" options. Pure. */
public record Args(List<String> words, Map<String, String> options) {
    private static final Pattern LABEL = Pattern.compile("legit|stop|(cheat|exploit|test):[a-z0-9_-]{1,32}");

    public static boolean validLabel(String label) { return LABEL.matcher(label).matches(); }

    /** @throws IllegalArgumentException for an option that is not allowed or lacks its value */
    public static Args parse(String tail, Set<String> allowed, Set<String> flags) {
        List<String> words = new ArrayList<>();
        Map<String, String> options = new HashMap<>();
        String[] parts = tail == null || tail.isBlank() ? new String[0] : tail.trim().split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].startsWith("--")) { words.add(parts[i]); continue; }
            String name = parts[i].substring(2).toLowerCase(Locale.ROOT);
            if (flags.contains(name)) options.put(name, "true");
            else if (!allowed.contains(name)) throw new IllegalArgumentException("Tuỳ chọn lạ: --" + name);
            else if (i + 1 >= parts.length) throw new IllegalArgumentException("Thiếu giá trị cho --" + name);
            else options.put(name, parts[++i]);
        }
        return new Args(words, options);
    }

    public int integer(String name, int fallback, int min, int max) {
        String raw = options.get(name);
        if (raw == null) return fallback;
        try {
            int value = Integer.parseInt(raw);
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new IllegalArgumentException("--" + name + " phải trong " + min + ".." + max);
    }

    public double decimal(String name, double fallback, double min, double max) {
        String raw = options.get(name);
        if (raw == null) return fallback;
        try {
            double value = Double.parseDouble(raw);
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new IllegalArgumentException("--" + name + " phải trong " + min + ".." + max);
    }
}
