package dev.trongphu.verifier.profile;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Guesses what a plugin does from its event handlers, the calls in its bytecode and its command and
 * permission names. A score is a heuristic, not a fact; the evidence is kept so a human can check it.
 */
public final class ProfileDetector {
    /** A capability is switched on at this score. */
    public static final int THRESHOLD = 4;

    public record Input(List<String> events, List<String> calls, List<String> commands, List<String> permissions) {}

    public record Profile(Map<Capability, Integer> scores, Map<Capability, List<String>> evidence) {
        public List<Capability> detected() {
            return scores.entrySet().stream().filter(e -> e.getValue() >= THRESHOLD)
                    .sorted((a, b) -> b.getValue() - a.getValue()).map(Map.Entry::getKey).toList();
        }
    }

    private record Signal(Capability capability, int weight, String source, String needle) {}

    private static final List<Signal> SIGNALS = new ArrayList<>();

    private static void add(Capability c, int weight, String source, String... needles) {
        for (String n : needles) SIGNALS.add(new Signal(c, weight, source, n));
    }

    static {
        add(Capability.ANTICHEAT, 3, "event", "PlayerMoveEvent", "PlayerVelocityEvent", "PlayerToggleFlightEvent");
        add(Capability.ANTICHEAT, 3, "call", "packetevents", "protocollib", "io.netty.channel.channelpipeline");
        add(Capability.ANTICHEAT, 2, "command", "anticheat", "alerts", "violations");
        add(Capability.ANTICHEAT, 2, "permission", "bypass", "alerts");
        add(Capability.COMBAT, 4, "event", "EntityDamageByEntityEvent");
        add(Capability.COMBAT, 2, "event", "EntityDamageEvent", "ProjectileHitEvent", "PlayerDeathEvent", "EntityDeathEvent");
        add(Capability.COMBAT, 2, "call", "#setvelocity", "#damage", "#setnodamageticks");
        add(Capability.ECONOMY, 5, "call", "net.milkbowl.vault");
        add(Capability.ECONOMY, 2, "call", "java.sql.");
        add(Capability.ECONOMY, 3, "command", "pay", "bal", "money", "shop", "sell", "buy", "trade", "auction", "bank", "eco", "ah");
        add(Capability.PROTECTION, 2, "event", "BlockBreakEvent", "BlockPlaceEvent", "BlockPistonExtendEvent",
                "BlockFromToEvent", "EntityExplodeEvent", "BlockExplodeEvent", "PlayerBucketEmptyEvent");
        add(Capability.PROTECTION, 3, "command", "claim", "region", "protect", "land", "plot");
        add(Capability.PERMISSION, 5, "call", "net.luckperms");
        add(Capability.PERMISSION, 3, "call", "#addattachment", "#setpermission", "#setop");
        add(Capability.PERMISSION, 3, "command", "rank", "perm", "group", "role");
        add(Capability.PERMISSION, 2, "event", "PlayerCommandPreprocessEvent", "PlayerCommandSendEvent");
        add(Capability.GUI, 4, "event", "InventoryClickEvent");
        add(Capability.GUI, 2, "event", "InventoryDragEvent", "InventoryCloseEvent");
        add(Capability.GUI, 2, "call", "#createinventory", "#openinventory", "#showdialog");
    }

    public static Profile detect(Input input) {
        Map<String, List<String>> sources = Map.of("event", input.events(), "call", input.calls(),
                "command", input.commands(), "permission", input.permissions());
        Map<Capability, Integer> scores = new EnumMap<>(Capability.class);
        Map<Capability, Map<String, Boolean>> seen = new EnumMap<>(Capability.class);
        for (Capability c : Capability.values()) { scores.put(c, 0); seen.put(c, new LinkedHashMap<>()); }
        for (Signal s : SIGNALS) {
            for (String value : sources.get(s.source())) {
                if (!matches(s, value)) continue;
                // one signal counts once, however many times it appears
                if (seen.get(s.capability()).put(s.source() + " " + value, true) == null) {
                    scores.merge(s.capability(), s.weight(), Integer::sum);
                }
                break;
            }
        }
        Map<Capability, List<String>> evidence = new EnumMap<>(Capability.class);
        seen.forEach((c, m) -> evidence.put(c, List.copyOf(m.keySet())));
        return new Profile(scores, evidence);
    }

    private static boolean matches(Signal s, String value) {
        String v = value.toLowerCase(Locale.ROOT), n = s.needle().toLowerCase(Locale.ROOT);
        return switch (s.source()) {
            case "event" -> v.equals(n) || v.endsWith("." + n);
            // short command words must match a whole token, so "bal" does not match "balloon"
            case "command" -> java.util.Arrays.asList(v.split("[-_:. ]")).contains(n)
                    || (n.length() > 3 && v.contains(n));
            default -> v.contains(n);
        };
    }
}
