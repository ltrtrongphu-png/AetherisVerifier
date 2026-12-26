package dev.trongphu.verifier.adapter;

import org.bukkit.plugin.Plugin;

import java.util.UUID;

/** Turns the target plugin's own verdicts into flags. */
public interface VerificationAdapter {
    String id();

    boolean appliesTo(Plugin target);

    /** Subscribes; closing the returned handle unsubscribes. */
    AutoCloseable attach(Plugin owner, Plugin target, FlagSink sink) throws ReflectiveOperationException;

    @FunctionalInterface
    interface FlagSink {
        void flag(UUID playerId, String playerName, String check, double vl, String detail,
                  String source, boolean cancelled);
    }
}
