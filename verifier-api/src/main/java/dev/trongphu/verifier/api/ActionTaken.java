package dev.trongphu.verifier.api;

import java.util.UUID;

/** flagId có thể null nếu hành động không gắn với flag cụ thể. */
public record ActionTaken(UUID flagId, UUID playerId, ActionType type, String detail) {}
