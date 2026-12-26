package dev.trongphu.verifier.scenario;

import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.session.SessionManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** One scenario per player. Ticks on the player's own scheduler, so it is Folia safe. */
public final class ScenarioRunner implements Listener {
    private static final class Run {
        final Scenario scenario;
        final RoundMachine machine;
        final CommandSender starter;
        final BossBar bar = BossBar.bossBar(Component.empty(), 1, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        ScheduledTask task;

        Run(Scenario scenario, CommandSender starter) {
            this.scenario = scenario;
            this.machine = new RoundMachine(scenario);
            this.starter = starter;
        }
    }

    private final SessionManager manager;
    private final Map<UUID, Run> runs = new ConcurrentHashMap<>();
    private final Map<UUID, BossBar> manualBars = new ConcurrentHashMap<>();
    private volatile Map<String, Scenario> scenarios = Map.of();

    public ScenarioRunner(SessionManager manager) { this.manager = manager; }

    /** Returns an error message, or null. The previous set stays in place when the file is invalid. */
    public String load(Path file) {
        try {
            scenarios = Scenario.parse(Files.readString(file));
            return null;
        } catch (IOException | Yml.Error e) {
            return "scenarios.yml: " + e.getMessage();
        }
    }

    public Map<String, Scenario> scenarios() { return scenarios; }
    public boolean active(UUID player) { return runs.containsKey(player); }

    public void start(CommandSender sender, Player player, String name) {
        Scenario scenario = scenarios.get(name);
        if (scenario == null) { manager.say(sender, NamedTextColor.RED, "test.unknown", name); return; }
        if (!manager.busy()) { manager.say(sender, NamedTextColor.RED, "test.no-session"); return; }
        manager.schedulers().entity(player, () -> {
            UUID id = player.getUniqueId();
            Run run = new Run(scenario, sender);
            if (manager.labelOf(id) != null || runs.putIfAbsent(id, run) != null) {
                manager.say(sender, NamedTextColor.RED, "test.busy", player.getName());
                return;
            }
            for (String permission : manager.settings().bypassPermissions()) {
                if (player.hasPermission(permission)) {
                    manager.say(sender, NamedTextColor.YELLOW, "test.bypass", player.getName(), permission);
                }
            }
            player.showBossBar(run.bar);
            render(run);
            manager.say(player, NamedTextColor.GOLD, "test.instruction", scenario.instruction());
            run.task = manager.schedulers().entityRepeating(player, () -> tick(player, run), 20L);
        });
    }

    private void tick(Player player, Run run) {
        UUID id = player.getUniqueId();
        if (runs.get(id) != run) return;
        switch (run.machine.tick()) {
            case START_LABEL -> manager.startLabel(id, player.getName(), run.scenario.label(), run.scenario.name(),
                    run.machine.round());
            case END_LABEL -> manager.unlabel(id);
            case FINISHED -> {
                manager.unlabel(id);
                finish(player, run);
                manager.say(run.starter, NamedTextColor.GREEN, "test.done", player.getName(), run.scenario.name(),
                        run.machine.completed());
                return;
            }
            default -> {}
        }
        render(run);
    }

    private void render(Run run) {
        RoundMachine m = run.machine;
        int total = switch (m.phase()) {
            case COUNTDOWN -> run.scenario.countdownSeconds();
            case RUNNING -> run.scenario.durationSeconds();
            default -> run.scenario.restSeconds();
        };
        run.bar.name(Component.text(Lang.t("test.bar." + m.phase().name().toLowerCase(java.util.Locale.ROOT),
                run.scenario.name(), m.round(), run.scenario.rounds(), m.secondsLeft())));
        run.bar.color(m.phase() == RoundMachine.Phase.RUNNING ? BossBar.Color.RED : BossBar.Color.YELLOW);
        run.bar.progress(total == 0 ? 0 : Math.max(0f, Math.min(1f, (float) m.secondsLeft() / total)));
    }

    private void finish(Player player, Run run) {
        runs.remove(player.getUniqueId(), run);
        if (run.task != null) run.task.cancel();
        player.hideBossBar(run.bar);
    }

    /** The unfinished round is thrown away. */
    public void stop(CommandSender sender, Player player) {
        manager.schedulers().entity(player, () -> {
            Run run = runs.get(player.getUniqueId());
            if (run == null) { manager.say(sender, NamedTextColor.RED, "test.idle", player.getName()); return; }
            manager.discardLabel(player.getUniqueId());
            finish(player, run);
            manager.say(sender, NamedTextColor.GREEN, "test.stopped", player.getName(), run.machine.completed());
        });
    }

    /** Boss bar for a manual /verify label. label == null hides it. */
    public void manualBar(Player player, String label) {
        BossBar old = manualBars.remove(player.getUniqueId());
        if (old != null) player.hideBossBar(old);
        if (label == null) return;
        BossBar bar = BossBar.bossBar(Component.text(Lang.t("label.bar", label)), 1, BossBar.Color.BLUE,
                BossBar.Overlay.PROGRESS);
        manualBars.put(player.getUniqueId(), bar);
        player.showBossBar(bar);
    }

    private void discard(Player player, String reason) {
        Run run = runs.get(player.getUniqueId());
        if (run == null) return;
        int round = run.machine.round();
        if (!run.machine.discard()) return;
        manager.discardLabel(player.getUniqueId());
        manager.say(run.starter, NamedTextColor.YELLOW, "test.discarded", player.getName(), round, reason);
        manager.plugin().getLogger().info("Loại lượt " + round + " của " + player.getName() + ": " + reason);
        if (run.machine.phase() == RoundMachine.Phase.DONE) finish(player, run);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) { discard(event.getEntity(), "death"); }

    @EventHandler
    public void onWorld(PlayerChangedWorldEvent event) { discard(event.getPlayer(), "world-change"); }

    @EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        discard(player, "quit");
        Run run = runs.get(player.getUniqueId());
        if (run != null) finish(player, run);
        manualBars.remove(player.getUniqueId());
    }

    public void shutdown() {
        runs.keySet().forEach(manager::discardLabel);
        runs.clear();
    }
}
