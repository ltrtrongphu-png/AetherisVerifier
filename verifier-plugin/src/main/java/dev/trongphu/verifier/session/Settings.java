package dev.trongphu.verifier.session;

import dev.trongphu.verifier.adapter.BukkitEventAdapter;
import dev.trongphu.verifier.adapter.VerificationAdapter;
import dev.trongphu.verifier.eval.Gates;
import dev.trongphu.verifier.pipeline.EventPipeline;
import dev.trongphu.verifier.eval.Comparator.Thresholds;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Immutable view of config.yml. load() reports every invalid key instead of silently using a default. */
public record Settings(String language, int ringCapacity, int batchSize, int pingThreshold, double tpsThreshold,
                       long graceMillis, long minTrialMillis, int minSamples, boolean packetEvents,
                       Map<String, List<String>> categories, List<VerificationAdapter> adapters,
                       int retentionDays, int retentionMaxMb, Thresholds thresholds,
                       List<String> bypassPermissions, boolean webhookEnabled, String webhookUrl, Bots bots,
                       int shards, EventPipeline.WaitStrategy waitStrategy, Gates gates, Probes probes) {

    /** regionWorld "" means the protection probe has no region to test. */
    public record Probes(boolean stateLeak, List<String> economyCommands, List<String> economyInvariants,
                         List<String> guiCommands, List<String> denialPatterns, String regionWorld,
                         List<Integer> regionMin, List<Integer> regionMax, int burstRepeats, int combatSeconds) {}

    public record Schedule(long everyMinutes, String plugin, String level) {}

    public record Bots(boolean enabled, boolean testServer, int maxBots, String nodeCommand, double minTps,
                       String foliaWorld, List<Schedule> schedules, List<String> onJarChange, int soakMinutes,
                       Matrix matrix, boolean allowOp, int rampMillis) {}

    public record Matrix(List<Integer> pings, int jitter, List<Integer> botCounts, int seconds, int rounds,
                         double intensity, List<String> legit, List<String> cheats) {}

    public record Loaded(Settings settings, List<String> errors) {}

    public static Loaded load(FileConfiguration config) {
        List<String> errors = new ArrayList<>();
        Map<String, List<String>> categories = new HashMap<>();
        ConfigurationSection section = config.getConfigurationSection("check-categories");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                if (!section.isList(key)) errors.add("check-categories." + key + ": phải là danh sách");
                categories.put(key, section.getStringList(key));
            }
        }
        // Adapter keys from old configs that no longer exist are deliberately ignored.
        List<VerificationAdapter> adapters = new ArrayList<>();
        if (config.getBoolean("adapters.vulcan", true)) {
            adapters.add(new BukkitEventAdapter("vulcan", "Vulcan", "me.frep.vulcan.api.event.VulcanFlagEvent",
                    "getPlayer", "getCheck.getName", "getCheck.getVl", "getInfo"));
        }
        int index = 0;
        for (Map<?, ?> hook : config.getMapList("event-hooks")) {
            String plugin = value(hook, "plugin");
            String event = value(hook, "event");
            if (plugin.isEmpty() || event.isEmpty() || value(hook, "player").isEmpty()) {
                errors.add("event-hooks[" + index + "]: cần 'plugin', 'event' và 'player'");
            } else {
                adapters.add(new BukkitEventAdapter("custom:" + event.substring(event.lastIndexOf('.') + 1), plugin,
                        event, value(hook, "player"), value(hook, "check"), value(hook, "vl"), value(hook, "detail")));
            }
            index++;
        }

        index = 0;
        for (Map<?, ?> x : config.getMapList("extractors")) {
            String plugin = value(x, "plugin"), event = value(x, "eventClass"), player = value(x, "playerPath");
            if (plugin.isEmpty() || event.isEmpty() || player.isEmpty()) {
                errors.add("extractors[" + index + "]: cần 'plugin', 'eventClass' và 'playerPath'");
            } else {
                List<String> signals = new ArrayList<>();
                if (x.get("cancelSignals") instanceof List<?> l) l.forEach(o -> signals.add(String.valueOf(o)));
                adapters.add(new BukkitEventAdapter("extractor:" + event.substring(event.lastIndexOf('.') + 1), plugin,
                        event, player, value(x, "checkPath"), value(x, "severityPath"), value(x, "detailPath"),
                        value(x, "reasonPath"), signals));
            }
            index++;
        }

        String waitName = config.getString("pipeline.wait-strategy", "sleeping");
        EventPipeline.WaitStrategy wait = EventPipeline.WaitStrategy.parse(waitName);
        if (wait == null) {
            errors.add("pipeline.wait-strategy: chỉ nhận sleeping, yielding hoặc blocking");
            wait = EventPipeline.WaitStrategy.SLEEPING;
        }
        Gates gates = new Gates(number(config, "gates.max-fpr-upper-ci", -1, -1, 1, errors),
                number(config, "gates.min-recall", -1, -1, 1, errors),
                number(config, "gates.max-p99-handler-us", -1, -1, 1e9, errors),
                number(config, "gates.max-mspt-delta", -1, -1, 1000, errors));
        String regionWorld = config.getString("probes.protection.world", "");
        List<Integer> min = config.getIntegerList("probes.protection.min"), max = config.getIntegerList("probes.protection.max");
        if (!regionWorld.isEmpty()) {
            if (min.size() != 3 || max.size() != 3) {
                errors.add("probes.protection: min và max cần đúng 3 số x, y, z");
                regionWorld = "";
            } else {
                long volume = 1;
                for (int i = 0; i < 3; i++) volume *= Math.abs(max.get(i) - min.get(i)) + 1L;
                if (volume > 32_768) {
                    errors.add("probes.protection: vùng tối đa 32768 block");
                    regionWorld = "";
                }
            }
        }
        Probes probes = new Probes(bool(config, "probes.state-leak", true, errors),
                config.getStringList("probes.economy.commands"),
                config.contains("probes.economy.invariants") ? config.getStringList("probes.economy.invariants")
                        : List.of("no-money-gain", "no-negative", "no-item-gain"),
                config.getStringList("probes.gui.open-commands"),
                config.contains("probes.permission.denial-patterns")
                        ? config.getStringList("probes.permission.denial-patterns")
                        : List.of("(?i)permission", "(?i)unknown (or incomplete )?command", "(?i)không (có )?quyền"),
                regionWorld, min, max,
                (int) number(config, "probes.economy.repeats", 5, 1, 50, errors),
                (int) number(config, "probes.combat.seconds", 10, 3, 300, errors));
        for (String pattern : probes.denialPatterns()) {
            try {
                java.util.regex.Pattern.compile(pattern);
            } catch (java.util.regex.PatternSyntaxException e) {
                errors.add("probes.permission.denial-patterns: regex sai '" + pattern + "'");
            }
        }

        List<Schedule> schedules = new ArrayList<>();
        for (Map<?, ?> s : config.getMapList("bots.schedule")) {
            long every = s.get("every-minutes") instanceof Number n ? n.longValue() : 0;
            if (every < 1 || value(s, "plugin").isEmpty()) errors.add("bots.schedule: cần every-minutes >= 1 và plugin");
            else schedules.add(new Schedule(every, value(s, "plugin"),
                    value(s, "level").isEmpty() ? "smoke" : value(s, "level")));
        }
        Matrix matrix = new Matrix(ints(config, "bots.matrix.pings", List.of(0, 100, 300), 0, 2000, errors),
                (int) number(config, "bots.matrix.jitter", 20, 0, 1000, errors),
                ints(config, "bots.matrix.bot-counts", List.of(1), 1, 200, errors),
                (int) number(config, "bots.matrix.seconds", 15, 5, 3600, errors),
                (int) number(config, "bots.matrix.rounds", 1, 1, 1000, errors),
                number(config, "bots.matrix.intensity", 0.5, 0, 1, errors),
                profiles(config, "bots.matrix.legit", LEGIT_PROFILES, errors),
                profiles(config, "bots.matrix.cheats", CHEAT_PROFILES, errors));
        Bots bots = new Bots(bool(config, "bots.enabled", false, errors), bool(config, "bots.test-server", false, errors),
                (int) number(config, "bots.max-bots", 10, 1, 200, errors),
                config.getString("bots.node-command", "node"),
                number(config, "bots.stop-below-tps", 15, 0, 20, errors),
                config.getString("bots.folia-world", ""), schedules, config.getStringList("bots.on-jar-change"),
                (int) number(config, "bots.soak-minutes", 120, 1, 100_000, errors), matrix,
                bool(config, "bots.allow-op", false, errors),
                (int) number(config, "bots.ramp-ms", 250, 0, 60_000, errors));

        String language = config.getString("language", "vi");
        if (!language.equals("vi") && !language.equals("en")) errors.add("language: chỉ nhận vi hoặc en");

        Thresholds thresholds = new Thresholds(
                number(config, "compare.p99.warn-percent", 20, 0, 1e6, errors),
                number(config, "compare.p99.warn-millis", 0.5, 0, 1e6, errors),
                number(config, "compare.p99.fail-percent", 50, 0, 1e6, errors),
                number(config, "compare.p99.fail-millis", 1, 0, 1e6, errors),
                number(config, "compare.recall-drop.warn", 0.05, 0, 1, errors),
                number(config, "compare.recall-drop.fail", 0.10, 0, 1, errors),
                number(config, "compare.fpr-rise.warn", 0.02, 0, 1, errors),
                number(config, "compare.fpr-rise.fail", 0.05, 0, 1, errors),
                (long) number(config, "compare.min-listener-calls", 100, 1, 1e12, errors),
                (int) number(config, "evaluation.min-samples", 30, 1, 1e9, errors));

        String url = config.getString("webhook.url", "");
        boolean webhook = bool(config, "webhook.enabled", false, errors);
        if (webhook && !url.startsWith("https://")) errors.add("webhook.url: phải bắt đầu bằng https://");

        Settings settings = new Settings(language,
                (int) number(config, "pipeline.ring-capacity", 8192, 2, 1 << 20, errors),
                (int) number(config, "pipeline.batch-size", 256, 1, 100_000, errors),
                (int) number(config, "false-positive.ping-above", 200, 0, 100_000, errors),
                number(config, "false-positive.tps-below", 18.0, 0, 20, errors),
                (long) number(config, "evaluation.grace-millis", 1000, 0, 60_000, errors),
                (long) number(config, "evaluation.min-trial-millis", 3000, 0, 3_600_000, errors),
                thresholds.minSamples(), config.getBoolean("adapters.packetevents", true), categories, adapters,
                (int) number(config, "retention.max-days", 30, 0, 100_000, errors),
                (int) number(config, "retention.max-megabytes", 512, 0, 1_000_000, errors),
                thresholds, config.getStringList("evaluation.bypass-permissions"), webhook, url, bots,
                (int) number(config, "pipeline.shards", 4, 1, 64, errors), wait, gates, probes);
        return new Loaded(settings, errors);
    }

    public static final List<String> LEGIT_PROFILES =
            List.of("walk", "sprintjump", "parkour", "elytra", "ice", "slime", "water", "knockback", "pvp");
    public static final List<String> CHEAT_PROFILES =
            List.of("fly", "speed", "killaura", "reach", "autoclicker", "nofall", "timer");

    private static List<Integer> ints(FileConfiguration c, String key, List<Integer> fallback, int min, int max,
                                      List<String> errors) {
        if (!c.contains(key)) return fallback;
        List<?> raw = c.getList(key);
        List<Integer> out = new ArrayList<>();
        if (raw != null) {
            for (Object o : raw) {
                if (o instanceof Integer i && i >= min && i <= max) out.add(i);
            }
        }
        if (raw == null || out.isEmpty() || out.size() != raw.size()) {
            errors.add(key + ": phải là danh sách số nguyên " + min + ".." + max);
            return fallback;
        }
        return out;
    }

    private static List<String> profiles(FileConfiguration c, String key, List<String> allowed, List<String> errors) {
        if (!c.contains(key)) return allowed;
        List<String> list = c.getStringList(key);
        for (String p : list) {
            if (!allowed.contains(p)) errors.add(key + ": hồ sơ không tồn tại '" + p + "'");
        }
        return list;
    }

    private static double number(FileConfiguration c, String key, double fallback, double min, double max,
                                 List<String> errors) {
        Object value = c.get(key);
        if (value == null) return fallback;
        if (value instanceof Number n && n.doubleValue() >= min && n.doubleValue() <= max) return n.doubleValue();
        errors.add(key + ": phải là số trong khoảng " + trim(min) + ".." + trim(max) + ", đang là " + value);
        return fallback;
    }

    private static String trim(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }

    private static boolean bool(FileConfiguration c, String key, boolean fallback, List<String> errors) {
        Object value = c.get(key);
        if (value == null) return fallback;
        if (value instanceof Boolean b) return b;
        errors.add(key + ": phải là true hoặc false, đang là " + value);
        return fallback;
    }

    private static String value(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : value.toString();
    }
}
