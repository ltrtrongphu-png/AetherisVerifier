package dev.trongphu.verifier.api.v3;

import dev.trongphu.verifier.api.VerifierApi;
import org.bukkit.plugin.Plugin;

import java.util.UUID;

/**
 * Optional extension of {@link VerifierApi}. Load the v1 service and check {@code instanceof VerifierApiV3}.
 * Lets a plugin declare reactions PluginVerifier cannot see by itself (console commands it dispatches,
 * alerts sent over its own channel). Same threading contract as v1: any thread, never blocks or throws.
 */
public interface VerifierApiV3 extends VerifierApi {
    void reaction(Plugin source, UUID playerId, ReactionType type, String detail);
}
