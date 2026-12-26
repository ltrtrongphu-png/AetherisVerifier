package dev.trongphu.verifier.session;

import org.bukkit.configuration.file.YamlConfiguration;

/** Adds keys that are new in this version. Existing values are never changed. */
public final class ConfigMerge {
    private ConfigMerge() {}

    /** Returns true when something was added and the file should be saved. */
    public static boolean addMissing(YamlConfiguration user, YamlConfiguration defaults) {
        boolean keepCategories = user.contains("check-categories");
        boolean added = false;
        for (String key : defaults.getKeys(true)) {
            if (defaults.isConfigurationSection(key) || user.contains(key)) continue;
            // The category list belongs to the user once it exists.
            if (keepCategories && key.startsWith("check-categories.")) continue;
            user.set(key, defaults.get(key));
            user.setComments(key, defaults.getComments(key));
            added = true;
        }
        return added;
    }
}
