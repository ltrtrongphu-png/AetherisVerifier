package dev.trongphu.verifier.api;

import java.util.UUID;

/** category (fly, speed, killaura, reach...) để trống thì PluginVerifier đoán theo check-categories. */
public record Flag(UUID flagId, UUID playerId, String check, String category, double vl, String detail) {}
