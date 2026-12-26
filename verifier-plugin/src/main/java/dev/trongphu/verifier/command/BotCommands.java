package dev.trongphu.verifier.command;

import com.google.gson.JsonObject;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import dev.trongphu.verifier.bot.BotManager;
import dev.trongphu.verifier.bot.TestRunner;
import dev.trongphu.verifier.probe.ProbeRunner;
import dev.trongphu.verifier.profile.Capability;
import dev.trongphu.verifier.session.Session;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static dev.trongphu.verifier.command.VerifyCommand.suggest;
import static dev.trongphu.verifier.command.VerifyCommand.word;

/** /verify bot ... for groups of up to 100 bots. Everything blocking runs on an async thread. */
final class BotCommands {
    public static final List<String> PACKET_PRESETS = List.of("look_spam", "swing_burst", "move_delta",
            "onground_spoof", "use_item_burst", "slot_cycle", "attack_nearest", "custom_payload", "sequence_fuzz", "pong_unsolicited");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private final SessionManager manager;
    private final TestRunner tests;
    private final AtomicBoolean probing = new AtomicBoolean();

    BotCommands(SessionManager manager, TestRunner tests) {
        this.manager = manager;
        this.tests = tests;
    }

    private BotManager bots() { return tests.bots(); }

    private interface Work { void run() throws Exception; }

    private int async(CommandContext<CommandSourceStack> ctx, Work work) {
        CommandSender to = ctx.getSource().getSender();
        manager.schedulers().async(() -> {
            try {
                work.run();
            } catch (Exception e) {
                manager.say(to, NamedTextColor.RED, "bot.failed", e.getMessage());
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    private void ok(CommandContext<CommandSourceStack> ctx, String text) {
        manager.say(ctx.getSource().getSender(), NamedTextColor.GREEN, "bot.ok", text);
    }

    private Collection<String> targets() {
        List<String> out = new ArrayList<>(List.of("all"));
        bots().bots().stream().map(b -> b.group).distinct().forEach(out::add);
        bots().bots().forEach(b -> out.add(b.name));
        return out;
    }

    private static List<String> scenarios() {
        List<String> out = new ArrayList<>(List.of("idle", "auto"));
        for (Capability c : Capability.values()) out.add(c.key());
        out.addAll(Settings.LEGIT_PROFILES);
        out.addAll(Settings.CHEAT_PROFILES);
        return out;
    }

    private List<BotManager.Bot> team(String target) {
        List<BotManager.Bot> team = bots().select(target);
        if (team.isEmpty()) throw new IllegalStateException("Không có bot nào khớp " + target);
        return team;
    }

    private static String str(CommandContext<CommandSourceStack> ctx, String name) {
        return StringArgumentType.getString(ctx, name);
    }

    private static Args args(CommandContext<CommandSourceStack> ctx, String name, String... allowed) {
        return Args.parse(str(ctx, name), Set.of(allowed), Set.of("reorder"));
    }

    private static com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, String> tail(String name) {
        return Commands.argument(name, StringArgumentType.greedyString());
    }

    void attach(LiteralArgumentBuilder<CommandSourceStack> bot) {
        bot.then(Commands.literal("spawn").then(Commands.argument("count", IntegerArgumentType.integer(1, 100))
                        .executes(ctx -> spawn(ctx, new Args(List.of(), java.util.Map.of())))
                        .then(tail("options").suggests(suggest(BotCommands::scenarios))
                                .executes(ctx -> async(ctx, () -> doSpawn(ctx, args(ctx, "options", "group", "ramp-ms")))))))
                .then(Commands.literal("run").then(word("target", this::targets).then(word("scenario", BotCommands::scenarios)
                        .executes(ctx -> async(ctx, () -> scenario(ctx, team(str(ctx, "target")), str(ctx, "scenario")))))))
                .then(Commands.literal("packet").then(word("target", this::targets).then(tail("args")
                        .suggests(suggest(() -> PACKET_PRESETS)).executes(ctx -> async(ctx, () -> packet(ctx))))))
                .then(Commands.literal("grant").then(word("target", this::targets).then(tail("args")
                        .executes(ctx -> async(ctx, () -> grant(ctx))))))
                .then(Commands.literal("cmd").then(word("target", this::targets).then(tail("command")
                        .executes(ctx -> async(ctx, () -> command(ctx))))))
                .then(Commands.literal("net").then(word("group", this::targets).then(tail("args")
                        .executes(ctx -> async(ctx, () -> net(ctx))))))
                .then(Commands.literal("record")
                        .then(Commands.literal("start").then(word("name", List::of)
                                .executes(ctx -> async(ctx, () -> record(ctx, "start")))))
                        .then(Commands.literal("stop").then(word("name", List::of)
                                .executes(ctx -> async(ctx, () -> record(ctx, "stop"))))))
                .then(Commands.literal("replay").then(word("name", this::recordings)
                        .executes(ctx -> async(ctx, () -> replay(ctx, 1.0)))
                        .then(tail("options").executes(ctx -> async(ctx, () ->
                                replay(ctx, args(ctx, "options", "speed").decimal("speed", 1.0, 0.1, 10)))))));
    }

    private int spawn(CommandContext<CommandSourceStack> ctx, Args options) {
        return async(ctx, () -> doSpawn(ctx, options));
    }

    private void doSpawn(CommandContext<CommandSourceStack> ctx, Args options) throws Exception {
        int count = IntegerArgumentType.getInteger(ctx, "count");
        String scenario = options.words().isEmpty() ? "idle" : options.words().getFirst();
        if (!scenarios().contains(scenario)) throw new IllegalArgumentException("Kịch bản lạ: " + scenario);
        String group = options.options().getOrDefault("group", "default");
        if (!NAME.matcher(group).matches() || group.equals("all")) throw new IllegalArgumentException("Tên nhóm không hợp lệ");
        int ramp = options.integer("ramp-ms", manager.settings().bots().rampMillis(), 0, 60_000);
        BotManager.Wave wave = bots().spawnWave(count, group, ramp);
        ok(ctx, "nhóm " + group + ": " + wave.joined() + " bot vào, " + wave.failed() + " lỗi "
                + wave.firstError());
        if (!scenario.equals("idle") && wave.joined() > 0) scenario(ctx, team(group), scenario);
    }

    /** A capability (or auto) runs probes against the connected sessions; anything else is a behaviour profile. */
    private void scenario(CommandContext<CommandSourceStack> ctx, List<BotManager.Bot> team, String scenario)
            throws Exception {
        if (scenario.equals("idle")) return;
        Capability capability = Capability.parse(scenario);
        if (capability == null && !scenario.equals("auto")) {
            if (!Settings.LEGIT_PROFILES.contains(scenario) && !Settings.CHEAT_PROFILES.contains(scenario)) {
                throw new IllegalArgumentException("Kịch bản lạ: " + scenario);
            }
            String label = Settings.CHEAT_PROFILES.contains(scenario) ? "cheat:" + scenario : "legit";
            for (BotManager.Bot b : team) manager.startLabel(b.id, b.name, label, "bot:" + scenario, 1);
            try {
                List<Thread> threads = team.stream().map(b -> Thread.ofVirtual().start(() ->
                        bots().request("profile", b.name, 90, "name", scenario, "seconds", 30, "intensity", 0.5))).toList();
                for (Thread t : threads) t.join();
                BotManager.sleep(1000);
            } finally {
                team.forEach(b -> manager.unlabel(b.id));
            }
            ok(ctx, "xong hồ sơ " + scenario);
            return;
        }
        if (manager.sessions().isEmpty()) throw new IllegalStateException("Chưa /verify connect plugin nào");
        if (!probing.compareAndSet(false, true)) throw new IllegalStateException("Đang có probe khác chạy");
        try {
            ProbeRunner runner = new ProbeRunner(manager, bots());
            for (Session session : manager.sessions()) {
                List<Capability> run = capability != null ? List.of(capability)
                        : session.profiles().stream().map(Capability::parse).filter(java.util.Objects::nonNull).toList();
                if (run.isEmpty()) ok(ctx, session.plugin() + ": không phát hiện hồ sơ, hãy connect --profile");
                for (Capability c : run) {
                    ok(ctx, "probe " + c.key() + " → " + session.plugin());
                    runner.run(session, c, team);
                }
                ok(ctx, "xong. /verify export " + session.id() + " all");
            }
        } finally {
            probing.set(false);
        }
    }

    private void packet(CommandContext<CommandSourceStack> ctx) {
        Args a = args(ctx, "args", "count", "interval-ms");
        if (a.words().isEmpty() || !PACKET_PRESETS.contains(a.words().getFirst())) {
            throw new IllegalArgumentException("Preset: " + String.join(", ", PACKET_PRESETS));
        }
        String preset = a.words().getFirst();
        int count = a.integer("count", 10, 1, 200), interval = a.integer("interval-ms", 50, 0, 5000);
        List<BotManager.Bot> team = team(str(ctx, "target"));
        List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = team.stream().map(b -> Thread.ofVirtual().start(() -> {
            try {
                bots().request("packet", b.name, 30 + count * interval / 1000, "preset", preset,
                        "count", count, "interval", interval);
            } catch (RuntimeException e) {
                errors.add(b.name + ": " + e.getMessage());
            }
        })).toList();
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        // close the latency window opened by the injected packets, unless a label owns it
        team.stream().filter(b -> manager.labelOf(b.id) == null).forEach(b -> manager.discardLabel(b.id));
        if (!errors.isEmpty()) throw new IllegalStateException(errors.size() + " bot lỗi: " + errors.getFirst());
        ok(ctx, preset + " x" + count + " trên " + team.size() + " bot");
    }

    private void grant(CommandContext<CommandSourceStack> ctx) throws Exception {
        Args a = args(ctx, "args", "ttl-sec");
        if (a.words().size() != 1) throw new IllegalArgumentException("grant <bot|nhóm> <quyền|op> [--ttl-sec n]");
        int ttl = a.integer("ttl-sec", 60, 1, 600);
        String what = a.words().getFirst();
        List<BotManager.Bot> team = team(str(ctx, "target"));
        for (BotManager.Bot bot : team) {
            if (what.equalsIgnoreCase("op")) bots().grantOp(bot, ttl);
            else bots().grantFor(bot, what, ttl);
        }
        manager.plugin().getLogger().info(ctx.getSource().getSender().getName() + " cấp " + what + " cho "
                + team.size() + " bot trong " + ttl + "s");
        ok(ctx, what + " → " + team.size() + " bot, " + ttl + "s");
    }

    private void command(CommandContext<CommandSourceStack> ctx) {
        String line = str(ctx, "command");
        String command = line.startsWith("/") ? line : "/" + line;
        List<BotManager.Bot> team = team(str(ctx, "target"));
        bots().burst(team, b -> command, System.currentTimeMillis() + 300);
        ok(ctx, command + " từ " + team.size() + " bot");
    }

    private void net(CommandContext<CommandSourceStack> ctx) {
        Args a = args(ctx, "args");
        if (a.words().size() != 3) throw new IllegalArgumentException("net <nhóm> <pingMs> <jitterMs> <loss%> [--reorder]");
        Args values = new Args(List.of(), java.util.Map.of("ping", a.words().get(0), "jitter", a.words().get(1),
                "loss", a.words().get(2)));
        int ping = values.integer("ping", 0, 0, 2000), jitter = values.integer("jitter", 0, 0, 1000);
        double loss = values.decimal("loss", 0, 0, 50);
        List<BotManager.Bot> team = team(str(ctx, "group"));
        for (BotManager.Bot b : team) {
            bots().request("net", b.name, 10, "millis", ping, "jitter", jitter, "loss", loss,
                    "reorder", a.options().containsKey("reorder") ? 5 : 0);
        }
        ok(ctx, "mạng " + ping + "±" + jitter + " ms, mất " + loss + "% trên " + team.size() + " bot");
    }

    private static String checkName(String name) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Tên bản ghi: chữ, số, _ -");
        return name;
    }

    private void record(CommandContext<CommandSourceStack> ctx, String op) {
        String name = checkName(str(ctx, "name"));
        JsonObject reply = bots().request("record", null, 30, "op", op, "name", name);
        ok(ctx, op.equals("start") ? "đang ghi " + name : "đã lưu " + name + ": " + reply.get("frames").getAsInt() + " gói");
    }

    private void replay(CommandContext<CommandSourceStack> ctx, double speed) {
        String name = checkName(str(ctx, "name"));
        JsonObject reply = bots().request("replay", null, 3600, "name", name, "speed", speed);
        ok(ctx, "phát lại " + name + ": " + reply.get("sent").getAsInt() + " gói, bỏ qua "
                + reply.get("missing").getAsInt() + " (bot không còn)");
    }

    private Collection<String> recordings() {
        String[] files = manager.plugin().getDataFolder().toPath().resolve("bots/recordings").toFile().list();
        List<String> out = new ArrayList<>();
        if (files != null) for (String f : files) if (f.endsWith(".json")) out.add(f.substring(0, f.length() - 5));
        return out;
    }
}
