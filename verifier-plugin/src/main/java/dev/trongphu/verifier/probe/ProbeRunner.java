package dev.trongphu.verifier.probe;

import com.google.gson.JsonObject;
import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.bot.BotManager;
import dev.trongphu.verifier.profile.Capability;
import dev.trongphu.verifier.session.Session;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.session.Settings;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Drives the probe set of one capability against one session with real bots. Blocking: run on a
 * worker thread. A probe that cannot measure something reports INSUFFICIENT, never PASS.
 */
public final class ProbeRunner {
    private static final int MAX_COMMANDS = 30;

    private final SessionManager manager;
    private final BotManager bots;

    public ProbeRunner(SessionManager manager, BotManager bots) {
        this.manager = manager;
        this.bots = bots;
    }

    private Settings.Probes settings() { return manager.settings().probes(); }

    public void run(Session session, Capability capability, List<BotManager.Bot> team) {
        String probe = capability.key();
        if (team.isEmpty()) {
            report(session, probe, "INSUFFICIENT", "Không có bot", "");
            return;
        }
        try {
            switch (capability) {
                case ECONOMY -> economy(session, team);
                case GUI -> gui(session, team);
                case PERMISSION -> permission(session, team.getFirst());
                case PROTECTION -> protection(session, team.getFirst());
                case COMBAT -> combat(session, team);
                case ANTICHEAT -> anticheat(session, team);
            }
        } catch (RuntimeException | java.io.IOException e) {
            manager.plugin().getLogger().log(java.util.logging.Level.WARNING, "Probe " + probe, e);
            report(session, probe, "INSUFFICIENT", "Probe dừng giữa chừng", String.valueOf(e.getMessage()));
        }
    }

    private void report(Session session, String probe, String status, String title, String detail) {
        manager.finding(session, probe, status, title, detail);
    }

    private <T> T on(BotManager.Bot bot, java.util.function.Supplier<T> task) {
        return BotManager.await(manager.schedulers().entityGet(bot.player, task), 10);
    }

    // ---- economy

    private Invariants.State state(List<BotManager.Bot> team) {
        Map<String, Double> balances = new HashMap<>();
        Map<String, Integer> items = new HashMap<>();
        for (BotManager.Bot bot : team) {
            on(bot, () -> {
                Double balance = Snapshots.balance(bot.player);
                if (balance != null) balances.put(bot.name, balance);
                Snapshots.items(bot.player).forEach((k, v) -> items.merge(k, v, Integer::sum));
                return null;
            });
        }
        return new Invariants.State(balances, items);
    }

    private void economy(Session session, List<BotManager.Bot> team) {
        List<String> commands = settings().economyCommands();
        if (commands.isEmpty()) {
            report(session, "economy", "INSUFFICIENT", "Chưa khai báo probes.economy.commands",
                    "Ví dụ: [\"/pay {other} 10\", \"/sellall\"]");
            return;
        }
        if (team.size() < 2) {
            report(session, "economy", "INSUFFICIENT", "Cần ít nhất 2 bot", "");
            return;
        }
        Map<BotManager.Bot, String> next = new HashMap<>();
        for (int i = 0; i < team.size(); i++) next.put(team.get(i), team.get((i + 1) % team.size()).name);
        for (String command : commands) {
            Invariants.State before = state(team);
            for (int r = 0; r < settings().burstRepeats(); r++) {
                bots.burst(team, bot -> command.replace("{other}", next.get(bot)).replace("{self}", bot.name),
                        System.currentTimeMillis() + 500);
            }
            BotManager.sleep(3000); // async transactions settle
            Invariants.State after = state(team);
            for (var result : Invariants.check(before, after, settings().economyInvariants())) {
                report(session, "economy", result.status(), result.invariant() + " · " + command,
                        result.detail() + " · " + team.size() + " bot x " + settings().burstRepeats() + " đợt");
            }
        }
    }

    // ---- gui

    private void gui(Session session, List<BotManager.Bot> team) {
        List<String> commands = settings().guiCommands();
        if (commands.isEmpty()) {
            report(session, "gui", "INSUFFICIENT", Lang.t("finding.gui-not-configured.title"),
                    Lang.t("finding.gui-not-configured.detail"));
            return;
        }
        BotManager.Bot bot = team.getFirst();
        for (String command : commands) {
            bots.chat(bot, command);
            BotManager.sleep(800);
            JsonObject window = bots.request("window", bot.name, 10);
            if (!window.get("open").getAsBoolean()) {
                report(session, "gui", "INSUFFICIENT", command + " không mở GUI", "");
                continue;
            }
            Map<String, Integer> before = on(bot, () -> Snapshots.items(bot.player));
            JsonObject stress = bots.request("gui", bot.name, 60);
            int attempted = stress.has("attempted") ? stress.get("attempted").getAsInt() : 0;
            int completed = stress.has("completed") ? stress.get("completed").getAsInt() : 0;
            int failed = stress.has("failed") ? stress.get("failed").getAsInt() : 0;
            int skipped = stress.has("skipped") ? stress.get("skipped").getAsInt() : 7;
            BotManager.sleep(500);
            Map<String, Integer> after = on(bot, () -> Snapshots.items(bot.player));
            if (attempted < 7) {
                report(session, "gui", "INSUFFICIENT", Lang.t("finding.gui-incomplete.title", command),
                        Lang.t("finding.gui-incomplete.detail", attempted, skipped));
                continue;
            }
            var result = Invariants.check(new Invariants.State(Map.of(), before), new Invariants.State(Map.of(), after),
                    List.of("no-item-gain")).getFirst();
            String status = failed > 0 || !result.status().equals("PASS") ? "WARN" : "PASS";
            report(session, "gui", status, Lang.t("finding.gui-stress.title", command),
                    Lang.t("finding.gui-stress.detail", completed, failed, skipped, result.detail()));
        }
    }

    // ---- permission

    List<Command> commandsOf(Plugin target) {
        return BotManager.await(manager.schedulers().globalGet(() -> Bukkit.getCommandMap().getKnownCommands().values().stream()
                .filter(c -> c instanceof PluginIdentifiableCommand p && p.getPlugin() == target)
                .distinct().limit(MAX_COMMANDS).toList()), 10);
    }

    private void permission(Session session, BotManager.Bot bot) {
        Plugin target = session.target();
        List<Pattern> denial = settings().denialPatterns().stream().map(Pattern::compile).toList();
        if (denial.isEmpty()) {
            report(session, "permission", "INSUFFICIENT", Lang.t("finding.permission-patterns-missing.title"),
                    Lang.t("finding.permission-patterns-missing.detail"));
            return;
        }
        List<Command> guarded = commandsOf(target).stream().filter(c -> c.getPermission() != null
                && !on(bot, () -> c.testPermissionSilent(bot.player))).toList();
        if (guarded.isEmpty()) {
            report(session, "permission", "INSUFFICIENT", "Không có lệnh nào yêu cầu quyền mà bot thiếu", "");
            return;
        }
        Set<String> before = on(bot, () -> Snapshots.permissions(bot.player));
        int tried = 0, answered = 0;
        for (Command command : guarded) {
            List<String> variants = new ArrayList<>();
            variants.add(command.getName());
            variants.add(command.getName().toUpperCase(Locale.ROOT));
            variants.add(target.getName().toLowerCase(Locale.ROOT) + ":" + command.getName());
            variants.addAll(command.getAliases());
            for (String variant : variants) {
                bot.chat.clear();
                try {
                    bots.chat(bot, "/" + variant);
                } catch (IllegalStateException blocked) {
                    continue; // never send blocklisted commands
                }
                tried++;
                BotManager.sleep(400);
                List<String> replies = List.copyOf(bot.chat);
                if (replies.isEmpty()) continue;
                answered++;
                if (replies.stream().noneMatch(line -> denial.stream().anyMatch(p -> p.matcher(line).find()))) {
                    report(session, "permission", "WARN", "/" + variant + " trả lời không giống từ chối quyền",
                            "quyền " + command.getPermission() + " · " + replies.getFirst());
                }
            }
        }
        report(session, "permission", answered > 0 ? "INFO" : "INSUFFICIENT", "Đã thử " + tried + " biến thể",
                answered + " biến thể có phản hồi");
        Set<String> suggested = new java.util.HashSet<>();
        bots.request("tab", bot.name, 10, "text", "/").getAsJsonArray("matches")
                .forEach(m -> suggested.add(m.getAsString().replaceFirst("^/", "")));
        List<String> leaked = guarded.stream().map(Command::getName).filter(suggested::contains).toList();
        report(session, "permission", leaked.isEmpty() ? "PASS" : "WARN", "Tab-complete lộ lệnh cần quyền",
                leaked.isEmpty() ? "không" : leaked.toString());
        boolean op = on(bot, bot.player::isOp);
        Set<String> gained = new java.util.TreeSet<>(on(bot, () -> Snapshots.permissions(bot.player)));
        gained.removeAll(before);
        report(session, "permission", op || !gained.isEmpty() ? "FAIL" : "PASS", "Leo thang đặc quyền",
                op ? "bot đã thành OP" : gained.isEmpty() ? "không" : "quyền mới: " + gained);
    }

    // ---- protection

    private void protection(Session session, BotManager.Bot bot) {
        Settings.Probes p = settings();
        if (p.regionWorld().isEmpty()) {
            report(session, "protection", "INSUFFICIENT", "Chưa khai báo probes.protection (world, min, max)", "");
            return;
        }
        World world = BotManager.await(manager.schedulers().globalGet(() -> Bukkit.getWorld(p.regionWorld())), 10);
        if (world == null) {
            report(session, "protection", "INSUFFICIENT", "Không có world " + p.regionWorld(), "");
            return;
        }
        int[] lo = new int[3], hi = new int[3];
        for (int i = 0; i < 3; i++) {
            lo[i] = Math.min(p.regionMin().get(i), p.regionMax().get(i));
            hi[i] = Math.max(p.regionMin().get(i), p.regionMax().get(i));
        }
        Location edge = new Location(world, lo[0], lo[1], (lo[2] + hi[2]) / 2);
        // stand one block outside the low-x face, looking into the region
        bots.teleport(bot, edge.clone().add(-1.5, 0, 0.5));
        on(bot, () -> {
            var inventory = bot.player.getInventory();
            inventory.clear();
            inventory.addItem(ItemStack.of(Material.DIAMOND_PICKAXE), ItemStack.of(Material.STONE, 16),
                    ItemStack.of(Material.WATER_BUCKET), ItemStack.of(Material.TNT, 4), ItemStack.of(Material.FLINT_AND_STEEL));
            return null;
        });
        for (String vector : List.of("break", "place", "fluid", "explosion")) {
            String event = switch (vector) {
                case "break" -> "BlockBreakEvent";
                case "place" -> "BlockPlaceEvent";
                case "fluid" -> "PlayerBucketEmptyEvent";
                case "explosion" -> "EntityExplodeEvent";
                default -> throw new IllegalStateException(vector);
            };
            Location expectedEventLocation = vector.equals("explosion") ? edge.clone().add(-1, -1, 0) : edge;
            long cancellationsBefore = session.cancelledEvents(event, expectedEventLocation);
            Map<String, String> before = blocks(world, lo, hi);
            try {
                bots.request("boundary", bot.name, 30, "vector", vector, "x", edge.getBlockX(), "y", edge.getBlockY(),
                        "z", edge.getBlockZ());
            } catch (RuntimeException e) {
                report(session, "protection", "INSUFFICIENT", vector + ": bot không thực hiện được", e.getMessage());
                continue;
            }
            BotManager.sleep(vector.equals("explosion") ? 6000 : 2500);
            Map<String, String> after = blocks(world, lo, hi);
            List<String> changed = changes(before, after);
            boolean targetCancelled = session.cancelledEvents(event, expectedEventLocation) > cancellationsBefore;
            String status = protectionStatus(!changed.isEmpty(), targetCancelled);
            if (status.equals("FAIL")) {
                report(session, "protection", status, "Vượt biên từ ngoài vào: " + vector,
                        changed.size() + " block đổi: " + changed.stream().limit(5).collect(Collectors.joining("; ")));
            } else if (status.equals("PASS")) {
                report(session, "protection", status, "Vượt biên từ ngoài vào: " + vector,
                        "Plugin đích đã huỷ " + event + "; không block nào đổi.");
            } else {
                report(session, "protection", status, Lang.t("finding.protection-unproven.title", vector),
                        Lang.t("finding.protection-unproven.detail", event));
            }
        }
    }

    static String protectionStatus(boolean blockChanged, boolean targetCancelled) {
        if (blockChanged) return "FAIL";
        return targetCancelled ? "PASS" : "INSUFFICIENT";
    }

    static List<String> changes(Map<String, String> before, Map<String, String> after) {
        return after.entrySet().stream().filter(e -> !e.getValue().equals(before.get(e.getKey())))
                .map(e -> e.getKey() + " " + before.get(e.getKey()) + "->" + e.getValue()).sorted().toList();
    }

    /** Block types inside the box, read chunk by chunk on the owning region thread. */
    private Map<String, String> blocks(World world, int[] lo, int[] hi) {
        List<CompletableFuture<Map<String, String>>> parts = new ArrayList<>();
        for (int cx = lo[0] >> 4; cx <= hi[0] >> 4; cx++) {
            for (int cz = lo[2] >> 4; cz <= hi[2] >> 4; cz++) {
                int x0 = Math.max(lo[0], cx << 4), x1 = Math.min(hi[0], (cx << 4) + 15);
                int z0 = Math.max(lo[2], cz << 4), z1 = Math.min(hi[2], (cz << 4) + 15);
                parts.add(manager.schedulers().regionGet(new Location(world, x0, lo[1], z0), () -> {
                    Map<String, String> out = new HashMap<>();
                    for (int x = x0; x <= x1; x++) {
                        for (int y = lo[1]; y <= hi[1]; y++) {
                            for (int z = z0; z <= z1; z++) {
                                out.put(x + "," + y + "," + z, world.getBlockAt(x, y, z).getType().name());
                            }
                        }
                    }
                    return out;
                }));
            }
        }
        Map<String, String> all = new HashMap<>();
        parts.forEach(part -> all.putAll(BotManager.await(part, 30)));
        return all;
    }

    // ---- combat

    private void combat(Session session, List<BotManager.Bot> team) throws java.io.IOException {
        if (team.size() < 2) {
            report(session, "combat", "INSUFFICIENT", "Cần ít nhất 2 bot", "");
            return;
        }
        for (int i = 0; i + 1 < team.size(); i += 2) {
            bots.place(team.get(i), "pvp", i / 2, 0, true);
            bots.place(team.get(i + 1), "pvp", i / 2, 2, true);
        }
        CombatMonitor monitor = new CombatMonitor(manager.plugin(),
                team.stream().map(b -> b.id).collect(Collectors.toSet()));
        BotManager.await(manager.schedulers().globalGet(() -> {
            Bukkit.getPluginManager().registerEvents(monitor, manager.plugin());
            return null;
        }), 10);
        try {
            all(team, b -> bots.request("profile", b.name, settings().combatSeconds() + 30, "name", "autoclicker",
                    "seconds", settings().combatSeconds(), "intensity", 0.8));
            BotManager.sleep(500);
        } finally {
            BotManager.await(manager.schedulers().globalGet(() -> {
                HandlerList.unregisterAll(monitor);
                return null;
            }), 10);
        }
        long hits = monitor.hits.sum(), cancelled = monitor.cancelled.sum();
        if (hits + cancelled == 0) {
            report(session, "combat", "INSUFFICIENT", "Không ghi nhận hit nào (PvP tắt?)", "");
            return;
        }
        report(session, "combat", "INFO", "Hit registration", hits + " trúng, " + cancelled + " bị huỷ, "
                + monitor.velocities.sum() + " knockback, vận tốc lớn nhất " + String.format(Locale.ROOT, "%.3f",
                monitor.maxVelocity()));
        report(session, "combat", monitor.tooFast.sum() == 0 ? "PASS" : "WARN", "Hit lọt trong khung bất tử (cooldown bypass)",
                monitor.tooFast.sum() + " lần");
        report(session, "combat", monitor.cancelledButDamaged.sum() == 0 ? "PASS" : "FAIL",
                "Damage event bị huỷ nhưng vẫn mất máu", monitor.cancelledButDamaged.sum() + " lần");
    }

    // ---- anticheat

    private void anticheat(Session session, List<BotManager.Bot> team) throws java.io.IOException {
        Settings.Matrix m = manager.settings().bots().matrix();
        for (int round = 1; round <= m.rounds(); round++) {
            List<String> profiles = new ArrayList<>(m.legit());
            profiles.addAll(m.cheats());
            for (String profile : profiles) {
                String label = m.cheats().contains(profile) ? "cheat:" + profile : "legit";
                for (int i = 0; i < team.size(); i++) bots.place(team.get(i), profile, i, 0, true);
                Map<String, long[]> networkBefore = networkStats(team);
                for (BotManager.Bot b : team) manager.startLabel(b.id, b.name, label, "bot:" + profile, round);
                boolean completed = false;
                try {
                    all(team, b -> bots.request("profile", b.name, m.seconds() + 30, "name", profile,
                            "seconds", m.seconds(), "intensity", m.intensity()));
                    BotManager.sleep(1000);
                    Map<String, long[]> networkAfter = networkStats(team);
                    long dropped = 0, reordered = 0;
                    for (BotManager.Bot bot : team) {
                        long[] before = networkBefore.get(bot.name), after = networkAfter.get(bot.name);
                        dropped += Math.max(0, after[0] - before[0]);
                        reordered += Math.max(0, after[1] - before[1]);
                    }
                    if (!packetFlowComplete(0, 0, dropped, reordered)) {
                        report(session, "anticheat", "INSUFFICIENT",
                                Lang.t("finding.anticheat-network-incomplete.title", profile),
                                Lang.t("finding.anticheat-network-incomplete.detail", dropped, reordered));
                    } else {
                        completed = true;
                    }
                } finally {
                    if (completed) team.forEach(b -> manager.unlabel(b.id));
                    else team.forEach(b -> manager.discardLabel(b.id));
                }
            }
        }
        report(session, "anticheat", "INFO", "Đã chạy ma trận hành vi", "Xem confusion matrix, độ trễ và danh sách không phản ứng");
    }

    static boolean packetFlowComplete(long droppedBefore, long reorderedBefore,
                                      long droppedAfter, long reorderedAfter) {
        return droppedAfter <= droppedBefore && reorderedAfter <= reorderedBefore;
    }

    private Map<String, long[]> networkStats(List<BotManager.Bot> team) {
        Map<String, long[]> result = new HashMap<>();
        for (BotManager.Bot bot : team) {
            JsonObject stats = bots.request("net-stats", bot.name, 10);
            result.put(bot.name, new long[] {
                    stats.get("dropped").getAsLong(), stats.get("reordered").getAsLong()
            });
        }
        return result;
    }

    private static void all(List<BotManager.Bot> team, java.util.function.Consumer<BotManager.Bot> task) {
        var futures = team.stream().map(b -> CompletableFuture.runAsync(() -> task.accept(b),
                r -> Thread.ofVirtual().start(r))).toList();
        futures.forEach(f -> BotManager.await(f, 3700));
    }
}
