package dev.trongphu.verifier.bot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.errors.ErrorCollector;
import dev.trongphu.verifier.scan.StaticScanner;
import dev.trongphu.verifier.session.Session;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Runs one autotest or suite at a time on its own thread. */
public final class TestRunner {
    private static final long SETTLE = 400;

    private record Pending(String plugin, AutoTestPlan.Level level, long seed) {}

    private final SessionManager manager;
    private final BotManager bots;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final AtomicReference<Thread> running = new AtomicReference<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private ScheduledTask scheduler;
    private long minutes;

    public TestRunner(SessionManager manager, BotManager bots) {
        this.manager = manager;
        this.bots = bots;
    }

    public BotManager bots() { return bots; }
    public boolean busy() { return running.get() != null; }

    private Path dir(String name) { return manager.plugin().getDataFolder().toPath().resolve(name); }

    private boolean launch(CommandSender sender, Runnable body) {
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Exception e) {
                manager.plugin().getLogger().log(Level.WARNING, "Test run failed", e);
                if (manager.plugin().isEnabled()) {
                    manager.say(sender, NamedTextColor.RED, "bot.failed", String.valueOf(e.getMessage()));
                }
            } finally {
                running.set(null);
            }
        }, "PluginVerifier-test");
        thread.setDaemon(true);
        if (!running.compareAndSet(null, thread)) {
            manager.say(sender, NamedTextColor.RED, "bot.busy");
            return false;
        }
        thread.start();
        return true;
    }

    /** Emergency stop: interrupts the run, then removes every bot. */
    public void stopAll(CommandSender sender) {
        Thread thread = running.get();
        if (thread != null) thread.interrupt();
        manager.schedulers().async(() -> {
            bots.stopAll();
            manager.say(sender, NamedTextColor.GREEN, "bot.stopped-all");
        });
    }

    // ---------------------------------------------------------------- autotest

    /** Server thread safe: collects the plugin's commands, shows the plan and waits for confirmation. */
    public void propose(CommandSender sender, Plugin target, AutoTestPlan.Level level, long seed) {
        List<String> problems = bots.problems();
        if (!problems.isEmpty()) {
            manager.say(sender, NamedTextColor.RED, "bot.unsafe", String.join("; ", problems));
            return;
        }
        manager.schedulers().async(() -> {
            try {
                AutoTestPlan.Plan plan = plan(target, level, seed);
                pending.put(sender.getName(), new Pending(target.getName(), level, seed));
                Settings.Bots s = manager.settings().bots();
                manager.say(sender, NamedTextColor.GOLD, "autotest.plan", target.getName(), level, plan.steps().size(), seed);
                if (level == AutoTestPlan.Level.SOAK || level == AutoTestPlan.Level.ALL) {
                    manager.say(sender, NamedTextColor.GRAY, "autotest.soak", s.soakMinutes());
                }
                plan.untested().stream().limit(5).forEach(u -> manager.say(sender, NamedTextColor.GRAY, "autotest.untested", u));
                manager.say(sender, NamedTextColor.YELLOW, "autotest.confirm");
            } catch (Exception e) {
                manager.fail(sender, "autotest", e);
            }
        });
    }

    public void confirm(CommandSender sender) {
        Pending p = pending.remove(sender.getName());
        if (p == null) { manager.say(sender, NamedTextColor.RED, "autotest.nothing"); return; }
        run(sender, p.plugin(), p.level(), p.seed());
    }

    public boolean run(CommandSender sender, String pluginName, AutoTestPlan.Level level, long seed) {
        Plugin target = Bukkit.getPluginManager().getPlugin(pluginName);
        if (target == null || !target.isEnabled()) {
            manager.say(sender, NamedTextColor.RED, "plugin.unknown", pluginName);
            return false;
        }
        return launch(sender, () -> autotest(sender, target, level, seed));
    }

    private Map<String, Command> commandsOf(Plugin target) {
        String prefix = target.getName().toLowerCase(Locale.ROOT) + ":";
        Map<String, Command> out = new java.util.TreeMap<>();
        new HashMap<>(Bukkit.getCommandMap().getKnownCommands()).forEach((key, command) -> {
            boolean owned = key.startsWith(prefix)
                    || command instanceof PluginIdentifiableCommand pic && pic.getPlugin() == target;
            if (owned) out.put(key.substring(key.indexOf(':') + 1), command);
        });
        return out;
    }

    private AutoTestPlan.Plan plan(Plugin target, AutoTestPlan.Level level, long seed) throws IOException {
        List<AutoTestPlan.Cmd> commands = BotManager.await(manager.schedulers().globalGet(() ->
                commandsOf(target).entrySet().stream().map(e -> new AutoTestPlan.Cmd(e.getKey(),
                        e.getValue().getPermission(), e.getValue().getAliases())).toList()), 10);
        List<String> events = StaticScanner.withRules(manager.plugin().getDataFolder().toPath())
                .scan(Objects.requireNonNull(SessionManager.jarOf(target))).handlers().stream()
                .map(StaticScanner.Handler::event).toList();
        return AutoTestPlan.build(level, commands, events, seed);
    }

    /** Connects when needed; returns the session and whether this run opened it. */
    private Map.Entry<Session, Boolean> session(CommandSender sender, Plugin target) {
        Session existing = manager.find(target.getName());
        if (existing != null) return Map.entry(existing, false);
        CompletableFuture<Session> future = BotManager.await(
                manager.schedulers().globalGet(() -> manager.connect(sender, target)), 10);
        return Map.entry(BotManager.await(future, 30), true);
    }

    private void close(CommandSender sender, Plugin target, Map.Entry<Session, Boolean> session) {
        // Also runs after an interrupt, so clear the flag while the data is written.
        boolean interrupted = Thread.interrupted();
        try {
            bots.stopAll();
            if (session.getValue()) BotManager.await(manager.disconnect(sender, target.getName()), 30);
            BotManager.await(manager.export(sender, session.getKey().id(), Set.of("html", "json")), 60);
        } catch (RuntimeException e) {
            manager.plugin().getLogger().warning("Không đóng được phiên autotest: " + e.getMessage());
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void autotest(CommandSender sender, Plugin target, AutoTestPlan.Level level, long seed) {
        TestResult result = new TestResult();
        result.name = "autotest-" + target.getName() + "-" + level.name().toLowerCase(Locale.ROOT);
        result.level = level.name();
        result.seed = seed;
        result.rerun = "/verify autotest " + target.getName() + " " + level.name().toLowerCase(Locale.ROOT) + " " + seed;
        AutoTestPlan.Plan plan;
        try {
            plan = plan(target, level, seed);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        result.untested.addAll(plan.untested());
        var session = session(sender, target);
        Set<String> commandsRun = new LinkedHashSet<>(), eventsRun = new LinkedHashSet<>();
        try {
            BotManager.Bot bot = null;
            for (AutoTestPlan.Step step : plan.steps()) {
                if (Thread.currentThread().isInterrupted()) {
                    result.untested.add("Bị dừng trước bước " + step.id());
                    break;
                }
                if (!target.isEnabled()) {
                    result.untested.add("Plugin đích đã tắt trước bước " + step.id());
                    break;
                }
                boolean needsBot = !List.of("stress", "anticheat").contains(step.kind());
                long begin = System.currentTimeMillis();
                ErrorCollector errors = session.getKey().errors();
                Map<String, Long> before = counts(errors);
                String failure = null;
                try {
                    if (needsBot && (bot == null || bots.bot(bot.name) == null)) bot = bots.spawn("auto");
                    switch (step.kind()) {
                        case "stress" -> { bots.stopAll(); stress(session.getKey(), result); bot = null; }
                        case "anticheat" -> { bots.stopAll(); matrix(sender, result); bot = null; }
                        case "soak" -> soak(target, bot, commandsRun, result);
                        default -> bot = perform(target, bot, step, result);
                    }
                    BotManager.sleep(SETTLE);
                    switch (step.kind()) {
                        case "command", "noperm", "spam", "quit-gui", "tab" ->
                                commandsRun.add(step.value().split(" ", 2)[0]);
                        case "event" -> eventsRun.add(step.value());
                        default -> {}
                    }
                } catch (IOException e) {
                    result.steps.add(new TestResult.StepResult(step.id(), false, String.valueOf(e.getMessage()), 0));
                    result.untested.add("Không chạy được bot, bỏ các bước còn lại");
                    break;
                } catch (RuntimeException e) {
                    if (Thread.currentThread().isInterrupted()) continue;
                    failure = String.valueOf(e.getMessage());
                }
                String thrown = newErrors(errors, before);
                if (!thrown.isEmpty()) failure = (failure == null ? "" : failure + "\n") + thrown;
                String detail = failure != null ? failure : bot == null || bot.chat.isEmpty() ? "" : bot.chat.peekLast();
                result.steps.add(new TestResult.StepResult(step.id(), failure == null, detail,
                        System.currentTimeMillis() - begin));
            }
            result.coverage = "Lệnh " + commandsRun.size() + "/" + plan.commandsTotal() + ", sự kiện "
                    + eventsRun.size() + "/" + plan.eventsTotal();
        } finally {
            boolean lost = manager.pipeline().dropped(session.getKey().id()) > 0
                    || manager.pipeline().failed(session.getKey().id()) > 0;
            close(sender, target, session);
            finish(sender, result, lost);
        }
    }

    private static Map<String, Long> counts(ErrorCollector errors) {
        Map<String, Long> out = new HashMap<>();
        errors.snapshot().forEach(g -> out.put(g.fingerprint(), g.count()));
        return out;
    }

    private static String newErrors(ErrorCollector errors, Map<String, Long> before) {
        StringBuilder out = new StringBuilder();
        for (var g : errors.snapshot()) {
            if (g.count() > before.getOrDefault(g.fingerprint(), 0L)) {
                out.append(g.type()).append(": ").append(g.message()).append('\n').append(g.stack());
            }
        }
        return out.toString();
    }

    private Map<Material, Integer> inventory(BotManager.Bot bot) {
        return BotManager.await(manager.schedulers().entityGet(bot.player, () -> {
            Map<Material, Integer> out = new java.util.EnumMap<>(Material.class);
            for (ItemStack item : bot.player.getInventory().getContents()) {
                if (item != null && !item.isEmpty()) out.merge(item.getType(), item.getAmount(), Integer::sum);
            }
            ItemStack cursor = bot.player.getItemOnCursor();
            if (!cursor.isEmpty()) out.merge(cursor.getType(), cursor.getAmount(), Integer::sum);
            return out;
        }), 10);
    }

    private BotManager.Bot perform(Plugin target, BotManager.Bot bot, AutoTestPlan.Step step, TestResult result)
            throws IOException {
        String value = step.value();
        switch (step.kind()) {
            case "rejoin" -> { return bots.rejoin(bot); }
            case "command" -> {
                Command command = Bukkit.getCommandMap().getCommand(value.split(" ", 2)[0]);
                if (command != null && command.getPermission() != null) {
                    bots.grant(bot, List.of(command.getPermission().split(";")));
                }
                bots.chat(bot, "/" + value);
                BotManager.sleep(SETTLE);
                clickThrough(bot, step.id(), result);
            }
            case "noperm" -> {
                bots.revoke(bot);
                bots.chat(bot, "/" + value);
            }
            case "tab" -> {
                var reply = bots.request("tab", bot.name, 10, "text", "/" + value + " ");
                int tried = 0;
                for (var match : reply.getAsJsonArray("matches")) {
                    String line = value + " " + match.getAsString();
                    if (CommandBlocklist.blocked(line, List.of())) continue;
                    bots.chat(bot, "/" + line);
                    BotManager.sleep(SETTLE);
                    if (++tried == 5) break;
                }
            }
            case "spam" -> {
                // Below the vanilla spam kick threshold.
                for (int i = 0; i < 8; i++) bots.chat(bot, "/" + value);
            }
            case "quit-gui" -> {
                Map<Material, Integer> before = inventory(bot);
                bots.chat(bot, "/" + value);
                BotManager.sleep(SETTLE);
                if (!bots.request("window", bot.name, 10).get("open").getAsBoolean()) return bot;
                BotManager.Bot next = bots.rejoin(bot);
                if (!inventory(next).equals(before)) {
                    result.suspicions.add(step.id() + ": kho đồ đổi sau khi thoát lúc GUI mở (cần người xem lại)");
                }
                return next;
            }
            case "event" -> trigger(bot, value);
            default -> throw new IllegalStateException("Bước lạ " + step.kind());
        }
        return bot;
    }

    /** Clicks the first slots of an open GUI and flags inventory changes for a human to review. */
    private void clickThrough(BotManager.Bot bot, String step, TestResult result) {
        var window = bots.request("window", bot.name, 10);
        if (!window.get("open").getAsBoolean()) return;
        Map<Material, Integer> before = inventory(bot);
        int clicks = 0;
        for (var slot : window.getAsJsonArray("slots")) {
            var current = bots.request("window", bot.name, 10);
            if (!current.get("open").getAsBoolean() || clicks++ == 6) break;
            bots.request("click", bot.name, 10, "slot", slot.getAsJsonObject().get("slot").getAsInt());
            BotManager.sleep(SETTLE);
        }
        bots.request("close", bot.name, 10);
        BotManager.sleep(SETTLE);
        if (!inventory(bot).equals(before)) {
            result.suspicions.add(step + ": kho đồ thay đổi sau thao tác GUI (nghi mất hoặc nhân đôi vật phẩm)");
        }
    }

    private org.bukkit.Location at(BotManager.Bot bot) {
        return BotManager.await(manager.schedulers().entityGet(bot.player, bot.player::getLocation), 10);
    }

    private void trigger(BotManager.Bot bot, String event) throws IOException {
        String action = switch (event) {
            case "PlayerMoveEvent" -> "walk";
            case "PlayerInteractEvent" -> "use";
            case "PlayerAnimationEvent" -> "attack";
            case "BlockBreakEvent" -> "dig";
            case "BlockPlaceEvent" -> "place";
            case "PlayerDropItemEvent" -> "drop";
            case "PlayerToggleSneakEvent" -> "sneak";
            case "PlayerToggleSprintEvent" -> "sprint";
            default -> null;
        };
        if (action != null) {
            if (action.equals("place") || action.equals("drop")) {
                BotManager.await(manager.schedulers().entityGet(bot.player, () -> bot.player.getInventory()
                        .addItem(ItemStack.of(Material.STONE, 4))), 10);
                BotManager.sleep(SETTLE);
            }
            bots.request("act", bot.name, 30, "name", action, "millis", 1000);
            return;
        }
        switch (event) {
            case "AsyncChatEvent", "AsyncPlayerChatEvent" -> bots.chat(bot, "verifier test");
            case "PlayerDeathEvent", "PlayerRespawnEvent" -> BotManager.await(manager.schedulers()
                    .entityGet(bot.player, () -> { bot.player.setHealth(0); return null; }), 10);
            case "PlayerTeleportEvent" -> bots.teleport(bot, at(bot).add(2, 0, 0));
            case "PlayerChangedWorldEvent" -> {
                var home = at(bot);
                bots.teleport(bot, Bukkit.getWorlds().getFirst().getSpawnLocation());
                BotManager.sleep(1000);
                bots.teleport(bot, home);
            }
            default -> bots.rejoin(bot); // join and quit
        }
    }

    private void stress(Session session, TestResult result) throws IOException {
        int max = manager.settings().bots().maxBots();
        for (int stage : new int[] {10, 25, 50, 100}) {
            if (stage > max) {
                result.untested.add("Bậc " + stage + " bot vượt bots.max-bots=" + max);
                continue;
            }
            while (bots.bots().size() < stage) {
                bots.spawn("load");
                BotManager.sleep(200);
            }
            List<CompletableFuture<Void>> work = bots.bots().stream().map(b -> CompletableFuture.runAsync(() ->
                    bots.request("profile", b.name, 45, "name", "sprintjump", "seconds", 30, "intensity", 0.5))).toList();
            BotManager.await(CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)), 60);
            boolean folia = manager.schedulers().folia();
            double mspt = folia ? -1 : Bukkit.getAverageTickTime();
            double tps = folia ? manager.context().tps() : Bukkit.getTPS()[0];
            long p99 = worstP99(session);
            boolean overloaded = mspt > 50 || tps < 18;
            String detail = String.format(Locale.ROOT, "TPS %.1f, MSPT %s, p99 listener xấu nhất %.2f ms", tps,
                    mspt < 0 ? "n/a" : String.format(Locale.ROOT, "%.1f", mspt), p99 / 1e6);
            result.steps.add(new TestResult.StepResult("stress:" + stage, !overloaded, detail, 30_000));
            if (overloaded) {
                result.suspicions.add("Bắt đầu quá tải ở bậc " + stage + " bot");
                break;
            }
        }
        bots.stopAll();
    }

    private long worstP99(Session session) {
        try {
            return manager.repository().perfSamples(session.id()).stream().mapToLong(s -> s.p99()).max().orElse(0);
        } catch (java.sql.SQLException e) {
            return 0;
        }
    }

    private void soak(Plugin target, BotManager.Bot bot, Set<String> commands, TestResult result) {
        long end = System.currentTimeMillis() + manager.settings().bots().soakMinutes() * 60_000L;
        List<Long> heap = new ArrayList<>(), tasks = new ArrayList<>(), listeners = new ArrayList<>();
        while (System.currentTimeMillis() < end) {
            bots.request("profile", bot.name, 90, "name", "parkour", "seconds", 50, "intensity", 0.5);
            for (String command : commands) {
                bots.chat(bot, "/" + command.split(" ", 2)[0]);
                BotManager.sleep(1000);
            }
            BotManager.sleep(10_000);
            // Usage right after the last collection; no forced GC.
            heap.add(ManagementFactory.getMemoryPoolMXBeans().stream()
                    .filter(p -> p.getType() == MemoryType.HEAP && p.getCollectionUsage() != null)
                    .mapToLong(p -> p.getCollectionUsage().getUsed()).sum());
            if (!manager.schedulers().folia()) {
                tasks.add(Bukkit.getScheduler().getPendingTasks().stream().filter(t -> t.getOwner() == target).count());
            }
            listeners.add((long) HandlerList.getRegisteredListeners(target).size());
        }
        if (Trend.growing(heap, 64L << 20)) result.suspicions.add("Heap sau GC (cả server) tăng dần: nghi rò rỉ");
        if (Trend.growing(tasks, 3)) result.suspicions.add("Số task của plugin tăng dần: nghi rò rỉ");
        if (Trend.growing(listeners, 3)) result.suspicions.add("Số listener của plugin tăng dần: nghi rò rỉ");
        if (manager.schedulers().folia()) result.untested.add("Folia: không đếm được task của plugin");
    }

    /** Profiles x pings x bot counts. Bots label themselves; samples are marked "bot:". */
    private void matrix(CommandSender sender, TestResult result) throws IOException {
        Settings.Matrix m = manager.settings().bots().matrix();
        List<String> profiles = new ArrayList<>(m.legit());
        profiles.addAll(m.cheats());
        for (int count : m.botCounts()) {
            for (int ping : m.pings()) {
                for (String profile : profiles) {
                    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Đã dừng");
                    long begin = System.currentTimeMillis();
                    String id = "ac:" + profile + "@" + ping + "ms x" + count;
                    try {
                        cell(profile, ping, count, m);
                        result.steps.add(new TestResult.StepResult(id, true, "đã ghi mẫu (mô phỏng)",
                                System.currentTimeMillis() - begin));
                    } catch (IOException | RuntimeException e) {
                        if (Thread.currentThread().isInterrupted()) throw e;
                        bots.stopAll();
                        result.steps.add(new TestResult.StepResult(id, false, String.valueOf(e.getMessage()),
                                System.currentTimeMillis() - begin));
                    }
                    manager.say(sender, NamedTextColor.GRAY, "autotest.progress", id);
                }
            }
        }
        result.note += " Kết quả với bot là mô phỏng: không chứng minh AntiCheat bắt được mọi cheat client.";
    }

    private void cell(String profile, int ping, int count, Settings.Matrix m) throws IOException {
        boolean pair = profile.equals("pvp") || profile.equals("knockback");
        boolean fighting = pair || List.of("killaura", "reach", "autoclicker").contains(profile);
        int wanted = fighting ? Math.max(2, count) : count;
        while (bots.bots().size() < wanted) bots.spawn("ac");
        while (bots.bots().size() > wanted) bots.quit(bots.bots().getLast().name);
        List<BotManager.Bot> all = bots.bots();
        boolean legit = m.legit().contains(profile);
        // In attack profiles the last bot is only a target and gets no label.
        List<BotManager.Bot> actors = fighting && !pair ? all.subList(0, all.size() - 1) : all;
        for (int i = 0; i < all.size(); i++) {
            bots.request("ping", all.get(i).name, 10, "millis", ping, "jitter", ping == 0 ? 0 : m.jitter());
            // The last bot of an attack pair stands further away; "reach" starts beyond vanilla reach.
            double forward = fighting && i == all.size() - 1 ? (profile.equals("reach") ? 4.5 : 2.5) : 0;
            bots.place(all.get(i), profile, fighting ? 0 : i, forward, fighting);
        }
        for (int round = 1; round <= m.rounds(); round++) {
            for (BotManager.Bot b : actors) {
                manager.startLabel(b.id, b.name, legit ? "legit" : "cheat:" + profile,
                        "bot:" + profile + "@" + ping, round);
            }
            List<CompletableFuture<Void>> work = actors.stream().map(b -> CompletableFuture.runAsync(() ->
                    bots.request("profile", b.name, m.seconds() + 15, "name", profile, "seconds", m.seconds(),
                            "intensity", m.intensity()))).toList();
            try {
                BotManager.await(CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)), m.seconds() + 30);
            } catch (RuntimeException e) {
                actors.forEach(b -> manager.discardLabel(b.id));
                throw e;
            }
            actors.forEach(b -> manager.unlabel(b.id));
            BotManager.sleep(1500);
        }
    }

    // ---------------------------------------------------------------- suites

    public boolean suite(CommandSender sender, String name) {
        if (!name.matches("[a-zA-Z0-9_-]{1,40}")) {
            manager.say(sender, NamedTextColor.RED, "suite.missing", name);
            return false;
        }
        Suite suite;
        try {
            suite = Suite.parse(Files.readString(dir("suites").resolve(name + ".yml")));
        } catch (IOException e) {
            manager.say(sender, NamedTextColor.RED, "suite.missing", name);
            return false;
        } catch (RuntimeException e) {
            manager.say(sender, NamedTextColor.RED, "suite.syntax", name, e.getMessage());
            return false;
        }
        Plugin target = Bukkit.getPluginManager().getPlugin(suite.target());
        List<String> problems = bots.problems();
        if (target == null || !problems.isEmpty()) {
            manager.say(sender, NamedTextColor.RED, target == null ? "plugin.unknown" : "bot.unsafe",
                    target == null ? suite.target() : String.join("; ", problems));
            return false;
        }
        return launch(sender, () -> runSuite(sender, target, suite));
    }

    private void runSuite(CommandSender sender, Plugin target, Suite suite) {
        TestResult result = new TestResult();
        result.name = "suite-" + suite.name();
        result.level = "SUITE";
        result.rerun = "/verify suite run " + suite.name();
        var session = session(sender, target);
        try {
            List<BotManager.Bot> team = new ArrayList<>();
            for (int i = 0; i < suite.bots(); i++) team.add(bots.spawn("suite"));
            for (BotManager.Bot bot : team) {
                bots.grant(bot, suite.grants());
                for (Suite.Give give : suite.gives()) {
                    Material material = Material.matchMaterial(give.item());
                    if (material == null) throw new IllegalStateException("Vật phẩm không tồn tại: " + give.item());
                    BotManager.await(manager.schedulers().entityGet(bot.player, () ->
                            bot.player.getInventory().addItem(ItemStack.of(material, give.amount()))), 10);
                }
                bot.chat.clear();
            }
            Map<String, Long> atStart = counts(session.getKey().errors());
            for (BotManager.Bot bot : team) {
                int index = 0;
                for (Suite.Step step : suite.steps()) {
                    long begin = System.currentTimeMillis();
                    Map<String, Long> before = counts(session.getKey().errors());
                    String failure = null;
                    try {
                        switch (step.kind()) {
                            case "command" -> bots.chat(bot, "/" + step.text().replaceFirst("^/", ""));
                            case "chat" -> bots.chat(bot, step.text());
                            case "gui_click" -> bots.request("click", bot.name, 10, "slot", step.number());
                            case "wait_ticks" -> BotManager.sleep(step.number() * 50L);
                            default -> bots.request("act", bot.name, 30, "name", step.text(), "millis", 1000);
                        }
                        BotManager.sleep(SETTLE);
                    } catch (RuntimeException e) {
                        failure = String.valueOf(e.getMessage());
                    }
                    String thrown = newErrors(session.getKey().errors(), before);
                    if (!thrown.isEmpty()) failure = thrown;
                    result.steps.add(new TestResult.StepResult("bot" + team.indexOf(bot) + ":step" + (++index)
                            + ":" + step.kind(), failure == null, failure == null ? "" : failure,
                            System.currentTimeMillis() - begin));
                }
                int number = 0;
                for (Suite.Check check : suite.checks()) {
                    String failure = check(bot, check, session.getKey().errors(), atStart);
                    result.steps.add(new TestResult.StepResult("bot" + team.indexOf(bot) + ":assert" + (++number) + ":"
                            + check.kind(), failure == null, failure == null ? "" : failure, 0));
                }
                bots.revoke(bot);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } finally {
            close(sender, target, session);
            finish(sender, result, false);
        }
    }

    private String check(BotManager.Bot bot, Suite.Check check, ErrorCollector errors, Map<String, Long> atStart) {
        switch (check.kind()) {
            case "no_new_exceptions" -> {
                String thrown = newErrors(errors, atStart);
                return thrown.isEmpty() ? null : thrown;
            }
            case "chat_matches" -> {
                Pattern pattern = Pattern.compile(check.text());
                return bot.chat.stream().anyMatch(l -> pattern.matcher(l).find()) ? null
                        : "Không dòng chat nào khớp " + check.text();
            }
            default -> {
                Material material = Material.matchMaterial(check.text());
                if (material == null) return "Vật phẩm không tồn tại: " + check.text();
                int have = inventory(bot).getOrDefault(material, 0);
                boolean ok = check.kind().equals("inventory_min") ? have >= check.number() : have == check.number();
                return ok ? null : check.text() + ": có " + have + ", cần " + check.number();
            }
        }
    }

    // ---------------------------------------------------------------- results and schedules

    private void finish(CommandSender sender, TestResult result, boolean dataLost) {
        result.conclude(dataLost);
        try {
            Path out = dir("reports").resolve("autotest");
            Files.createDirectories(out);
            String base = result.name.replaceAll("[^A-Za-z0-9_-]", "_");
            try (Stream<Path> files = Files.list(out)) {
                Path previous = files.filter(f -> f.getFileName().toString().matches(Pattern.quote(base) + "-\\d+\\.json"))
                        .max(java.util.Comparator.comparing(f -> f.getFileName().toString())).orElse(null);
                if (previous != null) {
                    result.compareWith(gson.fromJson(Files.readString(previous), TestResult.class).failedIds());
                }
            }
            Files.writeString(out.resolve(base + "-" + result.started + ".json"), gson.toJson(result));
            Files.writeString(out.resolve(base + "-" + result.started + ".xml"), JUnitXml.write(result));
        } catch (IOException | RuntimeException e) {
            manager.plugin().getLogger().log(Level.WARNING, "Không ghi được kết quả test", e);
        }
        if (!manager.plugin().isEnabled()) return; // server is stopping: the files are written, nobody to tell
        manager.say(sender, result.verdict.equals("PASS") ? NamedTextColor.GREEN : result.verdict.equals("FAIL")
                        ? NamedTextColor.RED : NamedTextColor.YELLOW, "autotest.done", result.name, result.verdict,
                result.failedIds().size(), result.steps.size(), result.coverage);
        if (!result.newFailures.isEmpty()) {
            manager.say(sender, NamedTextColor.RED, "autotest.new-failures", String.join(", ", result.newFailures));
        }
        manager.say(sender, NamedTextColor.GRAY, "autotest.rerun", result.rerun);
        manager.plugin().getLogger().info(Lang.t("autotest.done", result.name, result.verdict, result.failedIds().size(),
                result.steps.size(), result.coverage));
    }

    /** Configured schedules run without confirmation: writing them in config.yml is the confirmation. */
    public void startSchedules() {
        scheduler = manager.schedulers().asyncRepeating(() -> {
            minutes++;
            for (Settings.Schedule s : manager.settings().bots().schedules()) {
                if (minutes % s.everyMinutes() == 0) scheduled(s.plugin(), s.level());
            }
        }, 60);
        manager.schedulers().async(this::checkJarChanges);
    }

    private void scheduled(String plugin, String levelName) {
        AutoTestPlan.Level level = AutoTestPlan.Level.parse(levelName);
        if (level == null || busy() || !bots.problems().isEmpty()) return;
        manager.schedulers().global(() -> run(Bukkit.getConsoleSender(), plugin, level,
                ThreadLocalRandom.current().nextInt(1_000_000)));
    }

    /** Runs a smoke test for watched plugins whose JAR differs from the last start. */
    private void checkJarChanges() {
        Path file = dir("jar-hashes.json");
        try {
            Map<String, String> old = new HashMap<>();
            if (Files.isRegularFile(file)) {
                gson.fromJson(Files.readString(file), com.google.gson.JsonObject.class).entrySet()
                        .forEach(e -> old.put(e.getKey(), e.getValue().getAsString()));
            }
            Map<String, String> now = new HashMap<>(old);
            for (String name : manager.settings().bots().onJarChange()) {
                Plugin plugin = BotManager.await(manager.schedulers().globalGet(
                        () -> Bukkit.getPluginManager().getPlugin(name)), 10);
                if (plugin == null) continue;
                String hash = SessionManager.sha256(SessionManager.jarOf(plugin));
                if (hash == null) continue;
                now.put(name, hash);
                if (old.containsKey(name) && !old.get(name).equals(hash)) {
                    BotManager.sleep(30_000); // let the server finish starting
                    scheduled(name, "smoke");
                }
            }
            Files.writeString(file, gson.toJson(now));
        } catch (IOException | RuntimeException e) {
            manager.plugin().getLogger().warning("Không kiểm tra được JAR thay đổi: " + e.getMessage());
        }
    }

    public void shutdown() {
        if (scheduler != null) scheduler.cancel();
        Thread thread = running.get();
        if (thread != null) thread.interrupt();
        bots.shutdown();
    }
}
