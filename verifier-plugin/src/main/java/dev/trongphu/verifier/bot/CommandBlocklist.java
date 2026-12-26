package dev.trongphu.verifier.bot;

import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/** Commands a bot never sends, whatever its permissions. */
public final class CommandBlocklist {
    private static final Set<String> COMMANDS = Set.of("stop", "restart", "reload", "rl", "op", "deop", "ban",
            "ban-ip", "banip", "pardon", "pardon-ip", "whitelist", "save-off", "kick", "execute", "sudo", "lp",
            "luckperms", "pex", "kill", "function", "datapack", "rm");
    private static final Set<String> DESTRUCTIVE = Set.of("delete", "del", "remove", "reset", "purge", "wipe",
            "clear", "clearall", "drop", "deleteall", "resetall", "reload", "restart", "stop", "ban");

    private CommandBlocklist() {}

    /** commandLine without or with a leading slash; aliases are the other names of the same command. */
    public static boolean blocked(String commandLine, Collection<String> aliases) {
        String[] parts = commandLine.strip().toLowerCase(Locale.ROOT).replaceFirst("^/+", "").split("\\s+");
        if (parts.length == 0) return false;
        if (COMMANDS.contains(bare(parts[0]))) return true;
        if (aliases.stream().anyMatch(a -> COMMANDS.contains(bare(a.toLowerCase(Locale.ROOT))))) return true;
        return Arrays.stream(parts).skip(1).anyMatch(DESTRUCTIVE::contains);
    }

    private static String bare(String name) { return name.substring(name.indexOf(':') + 1); }
}
