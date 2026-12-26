package dev.trongphu.verifier.profile;

import java.util.Locale;

/** Families of behaviour that have their own probes. */
public enum Capability {
    ANTICHEAT, COMBAT, ECONOMY, PROTECTION, PERMISSION, GUI;

    /** null for "auto" or an unknown name. */
    public static Capability parse(String name) {
        for (Capability c : values()) if (c.name().equalsIgnoreCase(name)) return c;
        return null;
    }

    public String key() { return name().toLowerCase(Locale.ROOT); }
}
