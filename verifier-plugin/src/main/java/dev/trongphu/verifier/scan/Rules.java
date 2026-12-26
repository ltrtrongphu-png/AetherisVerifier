package dev.trongphu.verifier.scan;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Rules {
    public record Rule(String id, String severity, String owner, String method, String message) {
        boolean matches(String internalOwner, String name) {
            return internalOwner.equals(owner.replace('.', '/')) && (method.equals("*") || method.equals(name));
        }
    }

    public record Loaded(List<Rule> rules, List<String> warnings) {}

    private static final Set<String> SEVERITIES = Set.of("low", "medium", "high");

    private Rules() {}

    public static Loaded load(Path userFile) {
        List<Rule> rules = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try (InputStream in = Rules.class.getResourceAsStream("/rules.yml")) {
            if (in != null) read(new InputStreamReader(in, StandardCharsets.UTF_8), rules, warnings, "rules.yml gốc");
            if (userFile != null && Files.isRegularFile(userFile)) {
                try (Reader reader = Files.newBufferedReader(userFile)) {
                    read(reader, rules, warnings, "rules.yml");
                }
            }
        } catch (IOException | RuntimeException e) {
            warnings.add("Không đọc được quy tắc: " + e.getMessage());
        }
        return new Loaded(rules, warnings);
    }

    private static void read(Reader reader, List<Rule> into, List<String> warnings, String source) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
        if (!(root instanceof Map<?, ?> map) || !(map.get("rules") instanceof List<?> list)) return;
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && m.get("id") != null && m.get("owner") != null && m.get("method") != null
                    && m.get("severity") != null && SEVERITIES.contains(m.get("severity").toString())) {
                into.add(new Rule(m.get("id").toString(), m.get("severity").toString(), m.get("owner").toString(),
                        m.get("method").toString(), String.valueOf(m.get("message"))));
            } else {
                warnings.add(source + ": bỏ qua quy tắc sai định dạng: " + item);
            }
        }
    }
}
