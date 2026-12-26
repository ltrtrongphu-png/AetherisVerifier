package dev.trongphu.verifier.bot;

import dev.trongphu.verifier.scenario.Yml;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** A user written test. Parsing reports the line of every mistake. */
public record Suite(String name, String target, int bots, List<String> grants, List<Give> gives, List<Step> steps,
                    List<Check> checks) {
    public record Give(String item, int amount) {}

    /** kind: command, chat, gui_click (number = slot), wait_ticks, act (text = action). */
    public record Step(String kind, String text, int number) {}

    /** kind: inventory_equals, inventory_min, chat_matches, no_new_exceptions. */
    public record Check(String kind, String text, int number) {}

    public static Suite parse(String source) {
        Yml rootNode = Yml.parse(source);
        Map<String, Yml> root = rootNode.map();
        for (var e : root.entrySet()) {
            if (!List.of("suite", "target", "bots", "setup", "steps", "assert", "teardown").contains(e.getKey())) {
                throw e.getValue().error("khoá lạ '" + e.getKey() + "'");
            }
        }
        for (String key : List.of("suite", "target", "steps")) {
            if (!root.containsKey(key)) throw rootNode.error("thiếu khoá '" + key + "'");
        }
        List<String> grants = new ArrayList<>();
        List<Give> gives = new ArrayList<>();
        if (root.containsKey("setup")) {
            for (Yml item : root.get("setup").list()) {
                for (var e : item.map().entrySet()) {
                    switch (e.getKey()) {
                        case "grant" -> e.getValue().list().forEach(p -> grants.add(p.string()));
                        case "give" -> {
                            var v = e.getValue().map();
                            gives.add(new Give(required(v, "item", e.getValue()).string(),
                                    v.containsKey("amount") ? v.get("amount").integer(1, 2304) : 1));
                        }
                        default -> throw e.getValue().error("setup chỉ có grant hoặc give");
                    }
                }
            }
        }
        List<Step> steps = new ArrayList<>();
        for (Yml item : root.get("steps").list()) {
            var map = item.map();
            if (map.size() != 1) throw item.error("mỗi bước đúng một hành động");
            var e = map.entrySet().iterator().next();
            Yml v = e.getValue();
            steps.add(switch (e.getKey()) {
                case "command", "chat", "act" -> new Step(e.getKey(), v.string(), 0);
                case "gui_click" -> new Step("gui_click", "", required(v.map(), "slot", v).integer(0, 89));
                case "wait_ticks" -> new Step("wait_ticks", "", v.integer(1, 72_000));
                default -> throw v.error("bước không hỗ trợ '" + e.getKey() + "'");
            });
        }
        List<Check> checks = new ArrayList<>();
        if (root.containsKey("assert")) {
            for (Yml item : root.get("assert").list()) {
                for (var e : item.map().entrySet()) {
                    Yml v = e.getValue();
                    switch (e.getKey()) {
                        case "inventory" -> {
                            var m = v.map();
                            String material = required(m, "item", v).string();
                            if (m.containsKey("equals")) {
                                checks.add(new Check("inventory_equals", material, m.get("equals").integer(0, 100_000)));
                            } else {
                                checks.add(new Check("inventory_min", material, required(m, "min", v).integer(0, 100_000)));
                            }
                        }
                        case "chat_matches" -> {
                            try {
                                Pattern.compile(v.string());
                            } catch (PatternSyntaxException bad) {
                                throw v.error("regex sai: " + bad.getDescription());
                            }
                            checks.add(new Check("chat_matches", v.string(), 0));
                        }
                        case "no_new_exceptions" -> {
                            if (v.bool()) checks.add(new Check("no_new_exceptions", "", 0));
                        }
                        default -> throw v.error("assert không hỗ trợ '" + e.getKey() + "'");
                    }
                }
            }
        }
        // Permissions are always revoked at the end; "teardown" is accepted for readability.
        return new Suite(root.get("suite").string(), root.get("target").string(),
                root.containsKey("bots") ? root.get("bots").integer(1, 200) : 1, grants, gives, steps, checks);
    }

    private static Yml required(Map<String, Yml> map, String key, Yml parent) {
        Yml v = map.get(key);
        if (v == null) throw parent.error("thiếu '" + key + "'");
        return v;
    }
}
