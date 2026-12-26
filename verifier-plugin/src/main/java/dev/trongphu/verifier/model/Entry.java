package dev.trongphu.verifier.model;

/** Everything that travels through the ring buffer. */
public sealed interface Entry {
    String sessionId();

    /** One flag from the target plugin plus the context at that moment. */
    record Evidence(String sessionId, long time, long tick, String playerId, String playerName,
                    String check, double vl, String detail, String source, boolean cancelled,
                    int ping, double tps, double mspt, String context,
                    boolean suspectFalsePositive, String suspectReason,
                    String category, String flagId) implements Entry {
        /** 1.0.0 shape: no category and no flag id. */
        public Evidence(String sessionId, long time, long tick, String playerId, String playerName,
                        String check, double vl, String detail, String source, boolean cancelled,
                        int ping, double tps, double mspt, String context,
                        boolean suspectFalsePositive, String suspectReason) {
            this(sessionId, time, tick, playerId, playerName, check, vl, detail, source, cancelled, ping, tps, mspt,
                    context, suspectFalsePositive, suspectReason, "", null);
        }
    }

    /** inferred = guessed from teleport/kick; false = reported by the AntiCheat itself. */
    record Action(String sessionId, long time, String playerId, String type, String detail,
                  String flagId, boolean inferred) implements Entry {}

    /** Ground truth window. Written when the window closes. */
    record Trial(String sessionId, String playerId, String playerName, String label,
                 long start, long end, String scenario, int round) implements Entry {
        public Trial(String sessionId, String playerId, String playerName, String label, long start, long end) {
            this(sessionId, playerId, playerName, label, start, end, "", 0);
        }
    }

    record Failure(String sessionId, long time, String listener, String event, String error) implements Entry {}

    /** latency -1 = no stimulus open. attribution: causal, reported, log, inferred. */
    record Reaction(String sessionId, long time, long tick, String playerId, String playerName, String type,
                    String stimulus, long latencyMillis, long latencyTicks, String attribution, String detail,
                    String chain) implements Entry {}

    /** Result of one probe check. status: PASS, INFO, WARN, FAIL, INSUFFICIENT. */
    record Finding(String sessionId, long time, String probe, String status, String title, String detail)
            implements Entry {}
}
