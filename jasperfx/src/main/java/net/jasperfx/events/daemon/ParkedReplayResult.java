package net.jasperfx.events.daemon;

/**
 * The result of replaying one parked identity.
 *
 * @param boundCeiling the sequence the replay read up to
 * @param exception    the failure when the identity failed again; null otherwise
 */
public record ParkedReplayResult(Object identity, ParkedReplayOutcome outcome, long boundCeiling, Throwable exception) {
    public ParkedReplayResult(Object identity, ParkedReplayOutcome outcome, long boundCeiling) {
        this(identity, outcome, boundCeiling, null);
    }
}
