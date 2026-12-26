package dev.trongphu.verifier.probe;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Reads player state. Call on the thread that owns the player. */
public final class Snapshots {
    private Snapshots() {}

    /** Item amounts per material, including the cursor. */
    public static Map<String, Integer> items(Player player) {
        Map<String, Integer> out = new HashMap<>();
        for (ItemStack item : player.getInventory().getContents()) count(out, item);
        count(out, player.getItemOnCursor());
        return out;
    }

    private static void count(Map<String, Integer> into, ItemStack item) {
        if (item != null && !item.getType().isAir()) into.merge(item.getType().name(), item.getAmount(), Integer::sum);
    }

    public static Set<String> permissions(Player player) {
        return player.getEffectivePermissions().stream().filter(PermissionAttachmentInfo::getValue)
                .map(PermissionAttachmentInfo::getPermission).collect(Collectors.toSet());
    }

    /** Balance through Vault, looked up reflectively so Vault stays optional; null without a provider. */
    public static Double balance(Player player) {
        try {
            for (Class<?> service : Bukkit.getServicesManager().getKnownServices()) {
                if (!service.getName().equals("net.milkbowl.vault.economy.Economy")) continue;
                RegisteredServiceProvider<?> provider = Bukkit.getServicesManager().getRegistration(service);
                if (provider == null) return null;
                Object value = service.getMethod("getBalance", OfflinePlayer.class).invoke(provider.getProvider(), player);
                return value instanceof Number n ? n.doubleValue() : null;
            }
            return null;
        } catch (ReflectiveOperationException e) {
            java.util.logging.Logger.getLogger("PluginVerifier").warning("Vault getBalance: " + e);
            return null;
        }
    }
}
