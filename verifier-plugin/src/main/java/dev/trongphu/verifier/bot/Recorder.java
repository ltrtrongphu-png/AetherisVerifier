package dev.trongphu.verifier.bot;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Records an admin's commands and GUI clicks and writes them as a suite. */
public final class Recorder implements Listener {
    private static final int MAX_STEPS = 1000;

    private static final class Recording {
        final String name, target;
        final List<String> lines = new ArrayList<>();
        long last = System.currentTimeMillis();

        Recording(String name, String target) {
            this.name = name;
            this.target = target;
        }

        synchronized void add(String line) {
            if (lines.size() >= MAX_STEPS) return;
            long now = System.currentTimeMillis();
            if (!lines.isEmpty()) lines.add("  - wait_ticks: " + Math.max(1, Math.min(1200, (now - last) / 50)));
            last = now;
            lines.add(line);
        }
    }

    private final Map<UUID, Recording> active = new ConcurrentHashMap<>();

    public boolean start(Player player, String name, String target) {
        return name.matches("[a-zA-Z0-9_-]{1,40}")
                && active.putIfAbsent(player.getUniqueId(), new Recording(name, target)) == null;
    }

    /** Returns the written file, or null when nothing was being recorded. */
    public Path stop(Player player, Path directory) throws IOException {
        Recording r = active.remove(player.getUniqueId());
        if (r == null) return null;
        Files.createDirectories(directory);
        Path file = directory.resolve(r.name + ".yml");
        Files.writeString(file, yaml(r.name, r.target, r.lines));
        return file;
    }

    static String yaml(String name, String target, List<String> lines) {
        StringBuilder out = new StringBuilder("suite: " + quote(name) + "\ntarget: " + quote(target) + "\nbots: 1\n");
        out.append(lines.isEmpty() ? "steps: []\n" : "steps:\n");
        lines.forEach(l -> out.append(l).append('\n'));
        return out.append("assert:\n  - no_new_exceptions: true\n").toString();
    }

    static String quote(String s) { return "'" + s.replace("'", "''").replaceAll("[\r\n]+", " ") + "'"; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Recording r = active.get(event.getPlayer().getUniqueId());
        String line = event.getMessage().substring(1);
        if (r != null && !line.startsWith("verify")) r.add("  - command: " + quote(line));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClick(InventoryClickEvent event) {
        Recording r = active.get(event.getWhoClicked().getUniqueId());
        if (r == null || event.getClickedInventory() != event.getView().getTopInventory()) return;
        r.add("  - gui_click: {slot: " + event.getRawSlot() + "}");
    }
}
