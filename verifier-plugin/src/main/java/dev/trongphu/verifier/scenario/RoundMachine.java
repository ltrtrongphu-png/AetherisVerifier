package dev.trongphu.verifier.scenario;

/** Countdown, run, rest, repeat. Pure, advanced once per second. */
public final class RoundMachine {
    public enum Phase { COUNTDOWN, RUNNING, REST, DONE }

    public enum Event { NONE, START_LABEL, END_LABEL, FINISHED }

    private final Scenario scenario;
    private Phase phase = Phase.COUNTDOWN;
    private int left;
    private int round = 1;
    private int completed;

    public RoundMachine(Scenario scenario) {
        this.scenario = scenario;
        this.left = scenario.countdownSeconds();
    }

    public Phase phase() { return phase; }
    public int secondsLeft() { return left; }
    public int round() { return round; }
    public int completed() { return completed; }

    public Event tick() {
        if (phase == Phase.DONE) return Event.NONE;
        if (left > 0) left--;
        if (left > 0) return Event.NONE;
        switch (phase) {
            case COUNTDOWN -> {
                phase = Phase.RUNNING;
                left = scenario.durationSeconds();
                return Event.START_LABEL;
            }
            case RUNNING -> {
                completed++;
                if (round >= scenario.rounds()) {
                    phase = Phase.DONE;
                    return Event.FINISHED;
                }
                phase = Phase.REST;
                left = scenario.restSeconds();
                return Event.END_LABEL;
            }
            default -> {
                round++;
                phase = Phase.COUNTDOWN;
                left = scenario.countdownSeconds();
                return Event.NONE;
            }
        }
    }

    /** The current round does not count; continue with the next one. Returns true if a label was open. */
    public boolean discard() {
        if (phase != Phase.RUNNING) return false;
        if (round >= scenario.rounds()) phase = Phase.DONE;
        else {
            phase = Phase.REST;
            left = Math.max(1, scenario.restSeconds());
        }
        return true;
    }
}
