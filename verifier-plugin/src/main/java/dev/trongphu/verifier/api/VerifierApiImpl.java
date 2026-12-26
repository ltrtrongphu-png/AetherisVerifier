package dev.trongphu.verifier.api;

import dev.trongphu.verifier.api.v3.ReactionType;
import dev.trongphu.verifier.api.v3.VerifierApiV3;
import dev.trongphu.verifier.session.SessionManager;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

/** Validates and forwards. Bad input from the AntiCheat must never reach the writer thread. */
public final class VerifierApiImpl implements VerifierApiV3 {
    private final SessionManager manager;

    public VerifierApiImpl(SessionManager manager) { this.manager = manager; }

    @Override
    public int apiVersion() { return VERSION; }

    @Override
    public boolean isObserving(Plugin antiCheat) { return manager.observing(antiCheat) != null; }

    @Override
    public void flag(Plugin source, Flag flag) {
        var session = manager.observing(source);
        if (session == null || flag == null || flag.playerId() == null) return;
        manager.apiFlag(session, flag);
    }

    @Override
    public void action(Plugin source, ActionTaken action) {
        var session = manager.observing(source);
        if (session == null || action == null || action.playerId() == null || action.type() == null) return;
        manager.apiAction(session, action);
    }

    @Override
    public void checkTiming(Plugin source, String check, long nanos) {
        var session = manager.observing(source);
        if (session == null || check == null || check.isEmpty() || nanos < 0) return;
        manager.apiTiming(session, check, nanos);
    }

    @Override
    public void reaction(Plugin source, UUID playerId, ReactionType type, String detail) {
        var session = manager.observing(source);
        if (session == null || playerId == null || type == null) return;
        manager.reaction(session, playerId, null, type, "reported", detail);
    }
}
