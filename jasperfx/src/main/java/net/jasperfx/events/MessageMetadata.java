package net.jasperfx.events;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a message published from a projection's side effects carries besides its body. JasperFx's
 * {@code MessageMetadata}; a setting that is null is not sent.
 */
public final class MessageMetadata {
    private String tenantId;
    private String causationId;
    private String correlationId;
    private String currentUserName;
    private Map<String, Object> headers;

    public MessageMetadata(String tenantId) {
        this.tenantId = tenantId;
    }

    /** The tenant and the correlation id of an event. */
    public static MessageMetadata from(EventEnvelope<?> event) {
        return new MessageMetadata(event.tenantId()).correlationId(event.correlationId());
    }

    public String tenantId() { return tenantId; }

    public MessageMetadata tenantId(String tenantId) { this.tenantId = tenantId; return this; }

    public String causationId() { return causationId; }

    public MessageMetadata causationId(String causationId) { this.causationId = causationId; return this; }

    public String correlationId() { return correlationId; }

    public MessageMetadata correlationId(String correlationId) { this.correlationId = correlationId; return this; }

    public String currentUserName() { return currentUserName; }

    public MessageMetadata currentUserName(String currentUserName) { this.currentUserName = currentUserName; return this; }

    /** The headers, or null when none was set. */
    public Map<String, Object> headers() { return headers; }

    public MessageMetadata withHeader(String key, Object value) {
        if (headers == null) headers = new LinkedHashMap<>();
        headers.put(key, value);
        return this;
    }

    public boolean causationIdEnabled() { return causationId != null; }

    public boolean correlationIdEnabled() { return correlationId != null; }

    public boolean headersEnabled() { return headers != null && !headers.isEmpty(); }

    public boolean userNameEnabled() { return currentUserName != null; }
}
