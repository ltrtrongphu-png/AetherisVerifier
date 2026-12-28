package dev.trongphu.verifier;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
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
import java.util.HashMap;
import java.util.Map;

/** Message table. {0}, {1}... are replaced by arguments; a file in plugins/AetherisVerifier/lang overrides keys. */
public final class Lang {
    private static volatile Map<String, String> table = Map.of();

    private Lang() {}

    public static void load(String language, Path overrideDir) {
        String code = "en".equalsIgnoreCase(language) ? "en" : "vi";
        Map<String, String> map = new HashMap<>();
        try (InputStream in = Lang.class.getResourceAsStream("/lang/" + code + ".yml")) {
            if (in != null) read(new InputStreamReader(in, StandardCharsets.UTF_8), map);
            Path custom = overrideDir == null ? null : overrideDir.resolve(code + ".yml");
            if (custom != null && Files.isRegularFile(custom)) {
                try (Reader reader = Files.newBufferedReader(custom)) {
                    read(reader, map);
                }
            }
        } catch (IOException | RuntimeException e) {
            java.util.logging.Logger.getLogger("AetherisVerifier").warning("Lang " + code + ": " + e.getMessage());
        }
        table = map;
    }

    private static void read(Reader reader, Map<String, String> into) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
        if (root instanceof Map<?, ?> map) map.forEach((k, v) -> into.put(String.valueOf(k), String.valueOf(v)));
    }

    public static String t(String key, Object... args) {
        String text = table.getOrDefault(key, key);
        for (int i = 0; i < args.length; i++) text = text.replace("{" + i + "}", String.valueOf(args[i]));
        return text;
    }

    /** Arguments are inserted as plain text, so names can never inject formatting. */
    public static Component msg(TextColor color, String key, Object... args) {
        return line(color, t(key, args));
    }

    public static Component line(TextColor color, String text) {
        return Component.text("[AetherisVerifier] ", NamedTextColor.AQUA).append(Component.text(text, color));
    }
}
