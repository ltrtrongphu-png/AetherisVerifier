package dev.trongphu.verifier.context;

import java.util.UUID;

interface PacketRates {
    String describe(UUID playerId);
    void forget(UUID playerId);
    void close();
}
