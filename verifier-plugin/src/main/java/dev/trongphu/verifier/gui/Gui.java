package dev.trongphu.verifier.gui;

import dev.trongphu.verifier.Lang;
import dev.trongphu.verifier.AetherisVerifierPlugin;
import dev.trongphu.verifier.bot.AutoTestPlan;
import dev.trongphu.verifier.bot.TestRunner;
import dev.trongphu.verifier.scenario.ScenarioRunner;
import dev.trongphu.verifier.session.SessionManager;
import dev.trongphu.verifier.storage.Repository;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/** Chest menus. Every click and drag in them is cancelled, so no item can be taken out or put in. */
public final class Gui implements Listener {
    private static final class Menu implements InventoryHolder {
        private final Inventory inventory;
        private final Map<Integer, Runnable> actions = new HashMap<>();
        private int next;

        Menu(String title) { inventory = Bukkit.createInventory(this, 54, Component.text(title)); }

        @Override
        public Inventory getInventory() { return inventory; }

        void set(int slot, Material icon, String name, List<String> lore, Runnable action) {
            ItemStack item = ItemStack.of(icon);
            item.editMeta(meta -> {
                meta.displayName(Component.text(name, NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
                meta.lore(lore.stream().map(l -> (Component) Component.text(l, NamedTextColor.GRAY)
                        .decoration(TextDecoration.ITALIC, false)).toList());
            });
            inventory.setItem(slot, item);
            if (action != null) actions.put(slot, action);
        }

        void add(Material icon, String name, List<String> lore, Runnable action) {
            if (next < 45) set(next++, icon, name, lore, action);
        }
    }

    private final AetherisVerifierPlugin plugin;
    private final SessionManager manager;
    private final ScenarioRunner scenarios;
    private final TestRunner tests;
    private final Map<UUID, String> compareFirst = new ConcurrentHashMap<>();

    public Gui(AetherisVerifierPlugin plugin, SessionManager manager, ScenarioRunner scenarios, TestRunner tests) {
        this.plugin = plugin;
        this.manager = manager;
        this.scenarios = scenarios;
        this.tests = tests;
    }

    private void open(Player player, Menu menu) {
        manager.schedulers().entity(player, () -> player.openInventory(menu.inventory));
    }

    private static boolean can(Player p, String permission) { return p.hasPermission("pluginverifier." + permission); }

    private void back(Menu menu, Player player) {
        menu.set(49, Material.ARROW, Lang.t("gui.back"), List.of(), () -> main(player));
    }

    private void close(Player player) { player.closeInventory(); }

    public void main(Player player) {
        Menu menu = new Menu("PluginVerifier");
        menu.set(10, Material.BOOK, Lang.t("gui.sessions"), List.of(), () -> sessions(player, 1));
        if (can(player, "control")) {
            menu.set(12, Material.COMPASS, Lang.t("gui.plugins"), List.of(), () -> plugins(player, 0));
            menu.set(14, Material.CLOCK, Lang.t("gui.test"), List.of(), () -> players(player));
            menu.set(28, Material.REDSTONE, Lang.t("gui.reload"), List.of(), () -> {
                close(player);
                player.performCommand("verify reload");
            });
        }
        if (can(player, "bot")) {
            menu.set(16, Material.ARMOR_STAND, Lang.t("gui.bots"), List.of(), () -> bots(player));
            menu.set(30, Material.BARRIER, Lang.t("gui.stop-all"), List.of(), () -> tests.stopAll(player));
        }
        menu.set(32, Material.PAPER, Lang.t("gui.status"), List.of(), () -> {
            close(player);
            player.performCommand("verify status");
        });
        open(player, menu);
    }

    private void sessions(Player player, int page) {
        manager.schedulers().async(() -> {
            try {
                List<Repository.SessionRow> rows = manager.repository().sessions(null, (page - 1) * 45, 45);
                Menu menu = new Menu(Lang.t("gui.sessions") + " " + page);
                for (var row : rows) {
                    menu.add(row.status().equals("running") ? Material.LIME_DYE : Material.BOOK, row.plugin(),
                            List.of(row.id(), String.valueOf(row.targetVersion()), row.status()),
                            () -> session(player, row.id()));
                }
                back(menu, player);
                if (page > 1) menu.set(45, Material.SPECTRAL_ARROW, "<<", List.of(), () -> sessions(player, page - 1));
                if (rows.size() == 45) menu.set(53, Material.SPECTRAL_ARROW, ">>", List.of(), () -> sessions(player, page + 1));
                open(player, menu);
            } catch (java.sql.SQLException e) {
                manager.fail(player, "gui", e);
            }
        });
    }

    private void session(Player player, String id) {
        Menu menu = new Menu(id.length() > 30 ? id.substring(0, 30) : id);
        menu.set(10, Material.PAPER, Lang.t("gui.info"), List.of(), () -> {
            close(player);
            manager.info(player, id);
        });
        menu.set(12, Material.WRITABLE_BOOK, Lang.t("gui.export"), List.of("json, html, csv"), () -> {
            close(player);
            manager.export(player, id, new LinkedHashSet<>(List.of("json", "html", "csv")));
        });
        String first = compareFirst.get(player.getUniqueId());
        menu.set(14, Material.COMPARATOR, Lang.t("gui.compare"), first == null ? List.of(Lang.t("gui.compare.pick"))
                : List.of(first, "->", id), () -> {
            if (first == null || first.equals(id)) {
                compareFirst.put(player.getUniqueId(), id);
                sessions(player, 1);
            } else {
                compareFirst.remove(player.getUniqueId());
                close(player);
                manager.compare(player, first, id);
            }
        });
        if (can(player, "delete")) {
            menu.set(16, Material.LAVA_BUCKET, Lang.t("gui.delete"), List.of(), () -> confirm(player, id,
                    () -> manager.delete(player, id, true)));
        }
        back(menu, player);
        open(player, menu);
    }

    private void confirm(Player player, String what, Runnable action) {
        Menu menu = new Menu(Lang.t("gui.confirm"));
        menu.set(20, Material.RED_CONCRETE, Lang.t("gui.confirm"), List.of(what), () -> {
            close(player);
            action.run();
        });
        menu.set(24, Material.GREEN_CONCRETE, Lang.t("gui.cancel"), List.of(), () -> main(player));
        open(player, menu);
    }

    private void plugins(Player player, int page) {
        Plugin[] all = Arrays.stream(Bukkit.getPluginManager().getPlugins())
                .filter(p -> p.isEnabled() && p != plugin).toArray(Plugin[]::new);
        Menu menu = new Menu(Lang.t("gui.plugins"));
        for (int i = page * 45; i < all.length && i < (page + 1) * 45; i++) {
            Plugin target = all[i];
            boolean connected = manager.find(target.getName()) != null;
            menu.add(connected ? Material.LIME_DYE : Material.GRAY_DYE, target.getName(), List.of(),
                    () -> plugin(player, target));
        }
        back(menu, player);
        if ((page + 1) * 45 < all.length) menu.set(53, Material.SPECTRAL_ARROW, ">>", List.of(), () -> plugins(player, page + 1));
        open(player, menu);
    }

    private void plugin(Player player, Plugin target) {
        Menu menu = new Menu(target.getName());
        boolean connected = manager.find(target.getName()) != null;
        menu.set(10, connected ? Material.RED_DYE : Material.LIME_DYE, connected ? "disconnect" : "connect", List.of(), () -> {
            close(player);
            if (connected) manager.disconnect(player, target.getName());
            else manager.connect(player, target);
        });
        menu.set(12, Material.SPYGLASS, "scan", List.of(), () -> {
            close(player);
            manager.scan(player, target, manager.find(target.getName()));
        });
        if (can(player, "bot")) {
            int slot = 27;
            for (AutoTestPlan.Level level : AutoTestPlan.Level.values()) {
                // Shows the plan first; running needs a second confirmation.
                menu.set(slot++, Material.ARMOR_STAND, "autotest " + level.name(), List.of(), () -> {
                    close(player);
                    tests.propose(player, target, level, ThreadLocalRandom.current().nextInt(1_000_000));
                });
            }
            menu.set(36, Material.GREEN_CONCRETE, "autotest confirm", List.of(), () -> {
                close(player);
                tests.confirm(player);
            });
        }
        back(menu, player);
        open(player, menu);
    }

    private void players(Player player) {
        Menu menu = new Menu(Lang.t("gui.test"));
        for (Player other : Bukkit.getOnlinePlayers()) {
            menu.add(Material.PLAYER_HEAD, other.getName(), List.of(), () -> scenarioMenu(player, other));
        }
        back(menu, player);
        open(player, menu);
    }

    private void scenarioMenu(Player player, Player target) {
        Menu menu = new Menu(target.getName());
        scenarios.scenarios().values().forEach(s -> menu.add(Material.CLOCK, s.name(),
                new ArrayList<>(List.of(s.label(), s.rounds() + " x " + s.durationSeconds() + "s")), () -> {
                    close(player);
                    scenarios.start(player, target, s.name());
                }));
        menu.set(45, Material.BARRIER, Lang.t("gui.stop"), List.of(), () -> {
            close(player);
            scenarios.stop(player, target);
        });
        back(menu, player);
        open(player, menu);
    }

    private void bots(Player player) {
        Menu menu = new Menu(Lang.t("gui.bots"));
        tests.bots().bots().forEach(b -> menu.add(Material.PLAYER_HEAD, b.name, List.of(Lang.t("gui.click-stop")), () -> {
            close(player);
            player.performCommand("verify bot stop " + b.name);
        }));
        menu.set(45, Material.EGG, "spawn 1", List.of(), () -> {
            close(player);
            player.performCommand("verify bot spawn 1");
        });
        String[] suites = plugin.getDataFolder().toPath().resolve("suites").toFile().list();
        if (suites != null) {
            for (String file : suites) {
                if (!file.endsWith(".yml")) continue;
                String name = file.substring(0, file.length() - 4);
                menu.add(Material.MAP, "suite " + name, List.of(), () -> {
                    close(player);
                    tests.suite(player, name);
                });
            }
        }
        menu.set(53, Material.BARRIER, Lang.t("gui.stop-all"), List.of(), () -> tests.stopAll(player));
        back(menu, player);
        open(player, menu);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof Menu menu)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != menu.inventory || !(event.getWhoClicked() instanceof Player player)) return;
        Runnable action = menu.actions.get(event.getSlot());
        // Opening or closing an inventory is not allowed inside the click event.
        if (action != null) manager.schedulers().entity(player, action);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu) event.setCancelled(true);
    }
}
