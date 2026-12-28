package dev.trongphu.verifier.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.AetherisVerifierPlugin;
import dev.trongphu.verifier.bot.AutoTestPlan;
import dev.trongphu.verifier.bot.BotManager;
import dev.trongphu.verifier.bot.Recorder;
import dev.trongphu.verifier.bot.TestRunner;
import dev.trongphu.verifier.eval.Evaluator;
import dev.trongphu.verifier.gui.Gui;
import dev.trongphu.verifier.profile.Capability;
import dev.trongphu.verifier.scenario.ScenarioRunner;
import dev.trongphu.verifier.session.Session;
import dev.trongphu.verifier.session.SessionManager;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

public final class VerifyCommand {
    public static final String VIEW = "pluginverifier.view";
    public static final String CONTROL = "pluginverifier.control";
    public static final String DELETE = "pluginverifier.delete";
    public static final String BOT = "pluginverifier.bot";

    private final AetherisVerifierPlugin plugin;
    private final SessionManager manager;
    private final ScenarioRunner scenarios;
    private final TestRunner tests;
    private final Recorder recorder;
    private final Gui gui;

    public VerifyCommand(AetherisVerifierPlugin plugin, SessionManager manager, ScenarioRunner scenarios,
                         TestRunner tests, Recorder recorder, Gui gui) {
        this.plugin = plugin;
        this.manager = manager;
        this.scenarios = scenarios;
        this.tests = tests;
        this.recorder = recorder;
        this.gui = gui;
    }

    public LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal("verify")
                .requires(src -> Stream.of(VIEW, CONTROL, DELETE, BOT).anyMatch(src.getSender()::hasPermission))
                .then(node("connect", CONTROL).then(word("plugin", this::enabledPlugins)
                        .executes(ctx -> withPlugin(ctx, p -> manager.connect(sender(ctx), p)))
                        .then(Commands.argument("options", StringArgumentType.greedyString())
                                .suggests(suggest(() -> List.of("--profile auto", "--profile anticheat",
                                        "--profile economy", "--profile combat", "--profile protection",
                                        "--profile permission", "--profile gui")))
                                .executes(this::connect))))
                .then(node("disconnect", CONTROL).then(word("plugin", this::connected)
                        .executes(ctx -> done(() -> manager.disconnect(sender(ctx), str(ctx, "plugin"))))))
                .then(node("scan", CONTROL).then(word("plugin", this::enabledPlugins)
                        .executes(ctx -> withPlugin(ctx, p -> manager.scan(sender(ctx), p, manager.find(p.getName()))))
                        .then(Commands.literal("--deep").executes(ctx -> withPlugin(ctx,
                                p -> manager.scan(sender(ctx), p, manager.find(p.getName()), true))))))
                .then(node("label", CONTROL).then(word("player", this::labelTargets)
                        .then(Commands.argument("label", StringArgumentType.greedyString())
                                .suggests(suggest(() -> List.of("legit", "cheat:fly", "cheat:speed",
                                        "cheat:killaura", "cheat:reach", "exploit:dupe", "test:smoke", "stop")))
                                .executes(this::label))))
                .then(test())
                .then(node("status", VIEW).executes(this::status))
                .then(export())
                .then(node("bench", VIEW).then(word("sessionId", manager::knownIds)
                        .executes(ctx -> done(() -> bench(sender(ctx), str(ctx, "sessionId"))))))
                .then(sessions())
                .then(node("info", VIEW).then(word("id", manager::knownIds)
                        .executes(ctx -> done(() -> manager.info(sender(ctx), str(ctx, "id"))))))
                .then(node("delete", DELETE).then(word("id", manager::knownIds)
                        .executes(ctx -> done(() -> manager.delete(sender(ctx), str(ctx, "id"), false)))
                        .then(Commands.literal("confirm")
                                .executes(ctx -> done(() -> manager.delete(sender(ctx), str(ctx, "id"), true))))))
                .then(node("compare", VIEW).then(word("before", manager::knownIds).then(word("after", manager::knownIds)
                        .executes(ctx -> done(() -> manager.compare(sender(ctx), str(ctx, "before"), str(ctx, "after")))))))
                .then(node("reload", CONTROL).executes(ctx -> done(() -> reload(sender(ctx)))))
                .then(node("gui", VIEW).executes(ctx -> {
                    if (!(sender(ctx) instanceof Player player)) return error(ctx, "player.only");
                    gui.main(player);
                    return Command.SINGLE_SUCCESS;
                }))
                .then(bot())
                .then(autotest())
                .then(node("suite", BOT).then(Commands.literal("run").then(word("name", this::suites)
                        .executes(ctx -> done(() -> tests.suite(sender(ctx), str(ctx, "name")))))))
                .then(record())
                .build();
    }

    private static LiteralArgumentBuilder<CommandSourceStack> node(String name, String permission) {
        return Commands.literal(name).requires(src -> src.getSender().hasPermission(permission));
    }

    public void reload(CommandSender sender) {
        if (manager.busy() || tests.busy()) {
            manager.say(sender, NamedTextColor.RED, "reload.busy");
            return;
        }
        List<String> problems = plugin.reloadSettings();
        if (problems.isEmpty()) manager.say(sender, NamedTextColor.GREEN, "reload.ok");
        else problems.forEach(p -> manager.say(sender, NamedTextColor.RED, "reload.invalid", p));
    }

    private LiteralArgumentBuilder<CommandSourceStack> test() {
        return node("test", CONTROL)
                .then(Commands.literal("stop").then(word("player", this::players).executes(ctx -> {
                    Player player = Bukkit.getPlayerExact(str(ctx, "player"));
                    if (player == null) return error(ctx, "player.offline");
                    return done(() -> scenarios.stop(sender(ctx), player));
                })))
                .then(word("scenario", () -> scenarios.scenarios().keySet()).then(word("player", this::players)
                        .executes(ctx -> {
                            Player player = Bukkit.getPlayerExact(str(ctx, "player"));
                            if (player == null) return error(ctx, "player.offline");
                            return done(() -> scenarios.start(sender(ctx), player, str(ctx, "scenario")));
                        })));
    }

    private LiteralArgumentBuilder<CommandSourceStack> export() {
        LiteralArgumentBuilder<CommandSourceStack> export = node("export", VIEW);
        var id = word("sessionId", manager::knownIds).executes(ctx -> export(ctx, Set.of("json", "html")));
        for (String format : List.of("json", "html", "csv", "junit")) {
            id.then(Commands.literal(format).executes(ctx -> export(ctx, Set.of(format))));
        }
        id.then(Commands.literal("both").executes(ctx -> export(ctx, Set.of("json", "html"))));
        id.then(Commands.literal("all").executes(ctx -> export(ctx, new LinkedHashSet<>(List.of("json", "html", "csv", "junit")))));
        return export.then(id);
    }

    private int export(CommandContext<CommandSourceStack> ctx, Set<String> formats) {
        return done(() -> manager.export(sender(ctx), str(ctx, "sessionId"), formats));
    }

    private LiteralArgumentBuilder<CommandSourceStack> sessions() {
        return node("sessions", VIEW)
                .executes(ctx -> done(() -> manager.list(sender(ctx), 1, null)))
                .then(Commands.argument("page", IntegerArgumentType.integer(1, 100_000))
                        .executes(ctx -> done(() -> manager.list(sender(ctx), IntegerArgumentType.getInteger(ctx, "page"), null)))
                        .then(word("plugin", this::enabledPlugins).executes(ctx -> done(() -> manager.list(sender(ctx),
                                IntegerArgumentType.getInteger(ctx, "page"), str(ctx, "plugin"))))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> bot() {
        LiteralArgumentBuilder<CommandSourceStack> bot = node("bot", BOT)
                .then(Commands.literal("do").then(word("bot", this::botNames)
                        .then(Commands.argument("action", StringArgumentType.greedyString())
                                .suggests(suggest(() -> List.of("chat", "click", "close", "walk", "jump", "attack",
                                        "use", "dig", "place", "open", "drop", "profile")))
                                .executes(this::botDo))))
                .then(Commands.literal("list").executes(ctx -> {
                    var list = tests.bots().bots();
                    manager.say(sender(ctx), NamedTextColor.AQUA, "bot.list", list.size(),
                            String.join(", ", list.stream().map(b -> b.name).toList()));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("stop")
                        .executes(ctx -> done(() -> tests.stopAll(sender(ctx))))
                        .then(Commands.literal("all").executes(ctx -> done(() -> tests.stopAll(sender(ctx)))))
                        .then(word("bot", this::botNames).executes(ctx -> {
                            String target = str(ctx, "bot");
                            CommandSender to = sender(ctx);
                            return done(() -> manager.schedulers().async(() -> {
                                var team = tests.bots().select(target);
                                team.forEach(b -> tests.bots().quit(b.name));
                                manager.say(to, NamedTextColor.GREEN, "bot.stopped", target + " (" + team.size() + ")");
                            }));
                        })));
        new BotCommands(manager, tests).attach(bot);
        return bot;
    }

    private int botDo(CommandContext<CommandSourceStack> ctx) {
        String name = str(ctx, "bot");
        String[] parts = str(ctx, "action").trim().split("\\s+", 2);
        String rest = parts.length > 1 ? parts[1] : "";
        CommandSender to = sender(ctx);
        return done(() -> manager.schedulers().async(() -> {
            try {
                BotManager bots = tests.bots();
                BotManager.Bot bot = bots.bot(name);
                if (bot == null) throw new IllegalStateException("Không có bot " + name);
                switch (parts[0]) {
                    case "chat" -> bots.chat(bot, rest);
                    case "click" -> bots.request("click", name, 10, "slot", Integer.parseInt(rest));
                    case "close" -> bots.request("close", name, 10);
                    case "profile" -> bots.request("profile", name, 75, "name", rest, "seconds", 10, "intensity", 0.5);
                    default -> bots.request("act", name, 70, "name", parts[0], "millis",
                            rest.isEmpty() ? 1000 : Math.min(60, Integer.parseInt(rest)) * 1000);
                }
                manager.say(to, NamedTextColor.GREEN, "bot.done", name, parts[0]);
            } catch (Exception e) {
                manager.say(to, NamedTextColor.RED, "bot.failed", e.getMessage());
            }
        }));
    }

    private LiteralArgumentBuilder<CommandSourceStack> autotest() {
        var plugin = word("plugin", this::enabledPlugins).executes(ctx -> propose(ctx, "smoke", null));
        var level = word("level", () -> Arrays.stream(AutoTestPlan.Level.values())
                .map(l -> l.name().toLowerCase(Locale.ROOT)).toList())
                .executes(ctx -> propose(ctx, str(ctx, "level"), null))
                .then(Commands.argument("seed", LongArgumentType.longArg())
                        .executes(ctx -> propose(ctx, str(ctx, "level"), LongArgumentType.getLong(ctx, "seed"))));
        return node("autotest", BOT)
                .then(Commands.literal("confirm").executes(ctx -> done(() -> tests.confirm(sender(ctx)))))
                .then(plugin.then(level));
    }

    private int propose(CommandContext<CommandSourceStack> ctx, String levelName, Long seed) {
        AutoTestPlan.Level level = AutoTestPlan.Level.parse(levelName);
        if (level == null) return error(ctx, "autotest.level");
        return withPlugin(ctx, p -> tests.propose(sender(ctx), p, level,
                seed != null ? seed : ThreadLocalRandom.current().nextInt(1_000_000)));
    }

    private LiteralArgumentBuilder<CommandSourceStack> record() {
        return node("record", BOT)
                .then(Commands.literal("start").then(word("name", List::of).then(word("plugin", this::enabledPlugins)
                        .executes(ctx -> {
                            if (!(sender(ctx) instanceof Player player)) return error(ctx, "player.only");
                            if (!recorder.start(player, str(ctx, "name"), str(ctx, "plugin"))) return error(ctx, "record.busy");
                            manager.say(player, NamedTextColor.GREEN, "record.started");
                            return Command.SINGLE_SUCCESS;
                        }))))
                .then(Commands.literal("stop").executes(ctx -> {
                    if (!(sender(ctx) instanceof Player player)) return error(ctx, "player.only");
                    try {
                        var file = recorder.stop(player, plugin.getDataFolder().toPath().resolve("suites"));
                        if (file == null) return error(ctx, "record.none");
                        manager.say(player, NamedTextColor.GREEN, "record.saved", file.getFileName());
                    } catch (java.io.IOException e) {
                        manager.fail(player, "record", e);
                    }
                    return Command.SINGLE_SUCCESS;
                }));
    }

    private int connect(CommandContext<CommandSourceStack> ctx) {
        Args options;
        try {
            options = Args.parse(str(ctx, "options"), Set.of("profile"), Set.of());
        } catch (IllegalArgumentException e) {
            return error(ctx, "error.generic", "connect", e.getMessage());
        }
        String name = options.options().getOrDefault("profile", "auto");
        Capability capability = Capability.parse(name);
        if (!options.words().isEmpty() || capability == null && !name.equalsIgnoreCase("auto")) {
            return error(ctx, "connect.profile");
        }
        return withPlugin(ctx, p -> manager.connect(sender(ctx), p, capability == null ? null : capability.key()));
    }

    private int label(CommandContext<CommandSourceStack> ctx) {
        String target = str(ctx, "player");
        String label = str(ctx, "label").trim().toLowerCase(Locale.ROOT);
        List<Player> players = new ArrayList<>();
        Player exact = Bukkit.getPlayerExact(target);
        if (exact != null) players.add(exact);
        else tests.bots().select(target).forEach(b -> players.add(b.player));
        if (players.isEmpty()) return error(ctx, "player.offline");
        if (!Args.validLabel(label)) return error(ctx, "label.invalid");
        if (players.stream().anyMatch(p -> scenarios.active(p.getUniqueId()))) return error(ctx, "label.scenario");
        CommandSender to = sender(ctx);
        String value = label.equals("stop") ? null : label.equals("legit") ? Evaluator.LEGIT : label;
        for (Player player : players) {
            manager.schedulers().entity(player, () -> {
                manager.label(player, value);
                scenarios.manualBar(player, value);
                manager.say(to, NamedTextColor.GREEN, "label.ok", player.getName(), label);
            });
        }
        return Command.SINGLE_SUCCESS;
    }

    private void bench(CommandSender to, String sessionId) {
        manager.schedulers().async(() -> {
            try {
                manager.pipeline().flush(3000);
                var b = manager.exporter().bench(sessionId);
                manager.say(to, NamedTextColor.AQUA, "bench.head", sessionId, b.gates().verdict().text(),
                        String.format(Locale.ROOT, "%.1f", b.handlerP99Nanos() / 1000.0),
                        b.baselineMspt() < 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", b.baselineMspt()),
                        b.meanMspt() < 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", b.meanMspt()));
                b.gates().checks().forEach(c -> manager.say(to, NamedTextColor.WHITE, "bench.gate",
                        c.verdict().text(), c.gate(), c.actual(), c.limit()));
                if (b.gates().checks().isEmpty()) manager.say(to, NamedTextColor.GRAY, "bench.nogates");
                b.latency().forEach(l -> manager.say(to, NamedTextColor.GRAY, "bench.latency", l.type(), l.count(),
                        l.p50Millis(), l.p95Millis()));
            } catch (IllegalArgumentException e) {
                manager.say(to, NamedTextColor.RED, "session.unknown", sessionId);
            } catch (Exception e) {
                manager.fail(to, "bench", e);
            }
        });
    }

    private int status(CommandContext<CommandSourceStack> ctx) {
        CommandSender to = sender(ctx);
        var pipeline = manager.pipeline();
        var context = manager.context();
        manager.say(to, NamedTextColor.AQUA, "status.ring", pipeline.pending(), pipeline.capacity(),
                pipeline.accepted(), pipeline.dropped(), pipeline.failed());
        manager.say(to, NamedTextColor.GRAY, "status.metrics", pipeline.shards(), pipeline.pending(),
                pipeline.coalesced(), context.packetsHooked() ? "PacketEvents" : "-", tests.bots().bots().size());
        if (manager.sessions().isEmpty()) manager.say(to, NamedTextColor.GRAY, "status.idle");
        else {
            manager.say(to, NamedTextColor.GRAY, "status.tps", String.format(Locale.ROOT, "%.1f", context.tps()),
                    context.mspt() < 0 ? "n/a" : String.format(Locale.ROOT, "%.1f", context.mspt()));
        }
        for (Session session : manager.sessions()) {
            manager.say(to, NamedTextColor.WHITE, "status.session", session.plugin(), session.id(), session.flags(),
                    session.adapters());
            manager.say(to, NamedTextColor.GRAY, "status.handler",
                    session.profiles().isEmpty() ? "-" : String.join(", ", session.profiles()),
                    session.handlerPercentile(0.5) / 1000, session.handlerPercentile(0.95) / 1000,
                    session.handlerPercentile(0.99) / 1000);
        }
        return Command.SINGLE_SUCCESS;
    }

    private int withPlugin(CommandContext<CommandSourceStack> ctx, Consumer<Plugin> action) {
        Plugin target = Bukkit.getPluginManager().getPlugin(str(ctx, "plugin"));
        if (target == null) return error(ctx, "plugin.unknown", str(ctx, "plugin"));
        action.accept(target);
        return Command.SINGLE_SUCCESS;
    }

    private static int done(Runnable action) {
        action.run();
        return Command.SINGLE_SUCCESS;
    }

    private int error(CommandContext<CommandSourceStack> ctx, String key, Object... args) {
        sender(ctx).sendMessage(Lang.msg(NamedTextColor.RED, key, args));
        return 0;
    }

    private static String str(CommandContext<CommandSourceStack> ctx, String name) {
        return StringArgumentType.getString(ctx, name);
    }

    private static CommandSender sender(CommandContext<CommandSourceStack> ctx) { return ctx.getSource().getSender(); }

    private Collection<String> enabledPlugins() {
        return Arrays.stream(Bukkit.getPluginManager().getPlugins()).filter(Plugin::isEnabled).map(Plugin::getName).toList();
    }

    private Collection<String> connected() { return manager.sessions().stream().map(Session::plugin).toList(); }
    private Collection<String> players() { return Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(); }
    private Collection<String> labelTargets() {
        List<String> out = new ArrayList<>(players());
        tests.bots().bots().stream().map(b -> b.group).distinct().forEach(out::add);
        return out;
    }

    private Collection<String> botNames() { return tests.bots().bots().stream().map(b -> b.name).toList(); }

    private Collection<String> suites() {
        String[] files = plugin.getDataFolder().toPath().resolve("suites").toFile().list();
        List<String> out = new ArrayList<>();
        if (files != null) {
            for (String f : files) if (f.endsWith(".yml")) out.add(f.substring(0, f.length() - 4));
        }
        return out;
    }

    static RequiredArgumentBuilder<CommandSourceStack, String> word(String name, Supplier<Collection<String>> options) {
        return Commands.argument(name, StringArgumentType.word()).suggests(suggest(options));
    }

    static SuggestionProvider<CommandSourceStack> suggest(Supplier<Collection<String>> options) {
        return (ctx, builder) -> {
            String typed = builder.getRemainingLowerCase();
            options.get().stream().filter(o -> o.toLowerCase(Locale.ROOT).startsWith(typed)).forEach(builder::suggest);
            return builder.buildFuture();
        };
    }
}
