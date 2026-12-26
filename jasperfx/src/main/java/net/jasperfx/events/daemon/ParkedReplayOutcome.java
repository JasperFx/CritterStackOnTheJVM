package net.jasperfx.events.daemon;

/** How the replay of a parked identity ended. */
public enum ParkedReplayOutcome {
    REPLAYED("Replayed"),
    DISCARDED("Discarded"),
    FAILED_AGAIN("FailedAgain"),
    NOT_PARKED("NotParked");

    private final String dotNetName;

    ParkedReplayOutcome(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    public String dotNetName() { return dotNetName; }
}
