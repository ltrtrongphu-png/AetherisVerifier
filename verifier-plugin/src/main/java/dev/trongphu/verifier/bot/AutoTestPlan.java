package dev.trongphu.verifier.bot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Builds the step list. Pure: the same inputs and seed always give the same steps. */
public final class AutoTestPlan {
    public enum Level { SMOKE, FUNCTIONAL, FUZZ, STRESS, SOAK, ANTICHEAT, ALL;
        public static Level parse(String s) {
            try {
                return valueOf(s.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public record Cmd(String name, String permission, List<String> aliases) {}

    /** kind: command, noperm, tab, event, spam, quit-gui, rejoin, stress, soak, anticheat. */
    public record Step(String id, String kind, String value) {}

    public record Plan(Level level, long seed, List<Step> steps, List<String> untested, int commandsTotal,
                       int eventsTotal) {}

    /** Events a bot can trigger, by simple class name. */
    private static final List<String> TRIGGERABLE = List.of("PlayerJoinEvent", "PlayerQuitEvent", "PlayerMoveEvent",
            "PlayerInteractEvent", "BlockBreakEvent", "BlockPlaceEvent", "PlayerDropItemEvent", "AsyncChatEvent",
            "AsyncPlayerChatEvent", "PlayerDeathEvent", "PlayerRespawnEvent", "PlayerToggleSneakEvent",
            "PlayerToggleSprintEvent", "PlayerAnimationEvent", "PlayerTeleportEvent", "PlayerChangedWorldEvent");

    private static final String[] FUZZ = {"", "-1", "0", "-2147483648", "99999999999999999999", "NaN", "1e309",
            "Ünï©ødé_テスト_😀", "A".repeat(180), "%s%n{0}", "<red><click:run_command:'/x'>x</click>", "' OR '1'='1",
            "../../x", "null", "@a"};

    private AutoTestPlan() {}

    public static Plan build(Level level, List<Cmd> commands, Collection<String> handledEvents, long seed) {
        List<Step> steps = new ArrayList<>();
        List<String> untested = new ArrayList<>();
        List<Cmd> safe = new ArrayList<>();
        for (Cmd c : commands.stream().sorted(java.util.Comparator.comparing(Cmd::name)).toList()) {
            if (CommandBlocklist.blocked(c.name(), c.aliases())) untested.add("Lệnh bị cấm: /" + c.name());
            else safe.add(c);
        }
        List<String> events = handledEvents.stream().map(e -> e.substring(e.lastIndexOf('.') + 1)).distinct()
                .sorted().toList();
        boolean all = level == Level.ALL;
        if (all || level == Level.SMOKE) {
            steps.add(new Step("smoke:rejoin", "rejoin", ""));
            safe.forEach(c -> steps.add(new Step("smoke:/" + c.name(), "command", c.name())));
        }
        if (all || level == Level.FUNCTIONAL) {
            for (Cmd c : safe) {
                if (c.permission() != null && !c.permission().isEmpty()) {
                    steps.add(new Step("functional:noperm:/" + c.name(), "noperm", c.name()));
                }
                steps.add(new Step("functional:tab:/" + c.name(), "tab", c.name()));
            }
            for (String event : events) {
                if (TRIGGERABLE.contains(event)) steps.add(new Step("functional:event:" + event, "event", event));
                else untested.add("Sự kiện bot không kích hoạt được: " + event);
            }
        }
        if (all || level == Level.FUZZ) {
            Random random = new Random(seed);
            for (Cmd c : safe) {
                for (int i = 0; i < 8; i++) {
                    StringBuilder line = new StringBuilder(c.name());
                    for (int a = random.nextInt(3); a >= 0; a--) line.append(' ').append(FUZZ[random.nextInt(FUZZ.length)]);
                    String text = line.length() > 250 ? line.substring(0, 250) : line.toString();
                    if (CommandBlocklist.blocked(text, c.aliases())) continue;
                    steps.add(new Step("fuzz:" + c.name() + ":" + i, "command", text));
                }
                steps.add(new Step("fuzz:spam:" + c.name(), "spam", c.name()));
                steps.add(new Step("fuzz:quit-gui:" + c.name(), "quit-gui", c.name()));
            }
        }
        if (all || level == Level.STRESS) steps.add(new Step("stress", "stress", ""));
        if (all || level == Level.SOAK) steps.add(new Step("soak", "soak", ""));
        if (level == Level.ANTICHEAT) steps.add(new Step("anticheat", "anticheat", ""));
        if (safe.isEmpty()) untested.add("Không tìm thấy lệnh nào của plugin");
        return new Plan(level, seed, steps, untested, commands.size(), events.size());
    }
}
