package net.jasperfx;

/** The state of a shard's agent. JasperFx's {@code AgentStatus}. */
public enum AgentStatus {
    /** The shard is processing events. */
    RUNNING("Running"),
    /** The shard has been stopped. */
    STOPPED("Stopped"),
    /** The shard was paused by failures and is started again after a time. */
    PAUSED("Paused");

    private final String dotNetName;

    AgentStatus(String dotNetName) {
        this.dotNetName = dotNetName;
    }

    /** The name .NET gives this value, which is the text a store keeps in its progression table. */
    public String dotNetName() { return dotNetName; }
}
