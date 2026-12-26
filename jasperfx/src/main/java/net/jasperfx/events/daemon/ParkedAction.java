package net.jasperfx.events.daemon;

/** What an operator asked to be done with a parked identity. The names stored are JasperFx's. */
public enum ParkedAction {
    REPLAY("Replay"),
    DISCARD("Discard");

    private final String dotNetName;

    ParkedAction(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    public String dotNetName() { return dotNetName; }
}
