package net.jasperfx.events;

import java.util.Map;

/** Stand-in for EventTests' NSubstitute IMetadataContext: settable values, nothing enabled by default. */
class TestMetadata implements MetadataContext {
    String tenantId = "TX";
    String causationId;
    String correlationId;
    String currentUserName;
    Map<String, Object> headers;
    boolean causationIdEnabled;
    boolean correlationIdEnabled;
    boolean headersEnabled;
    boolean userNameEnabled;

    @Override public String tenantId() { return tenantId; }
    @Override public String causationId() { return causationId; }
    @Override public String correlationId() { return correlationId; }
    @Override public String currentUserName() { return currentUserName; }
    @Override public Map<String, Object> headers() { return headers; }
    @Override public boolean causationIdEnabled() { return causationIdEnabled; }
    @Override public boolean correlationIdEnabled() { return correlationIdEnabled; }
    @Override public boolean headersEnabled() { return headersEnabled; }
    @Override public boolean userNameEnabled() { return userNameEnabled; }
}
