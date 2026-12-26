package net.jasperfx.events.upcasting;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A store's stand-in: the payload is JSON in memory and "the store's serializer" reads the two members of
 * {@link CartOpenedV1} out of it. It counts its reads, so a test can see which accessor a transformation used.
 * JasperFx's {@code StubUpcastPayload}, which reads with System.Text.Json; this module has no JSON library.
 */
final class StubUpcastPayload implements UpcastPayload {
    private final String json;
    int typedReads;
    int jsonReads;

    StubUpcastPayload(CartOpenedV1 data) {
        json = "{\"CartId\":\"" + data.cartId() + "\",\"ClientId\":\"" + data.clientId() + "\"}";
    }

    @Override
    public <T> T as(Class<T> type) {
        typedReads++;
        if (type != CartOpenedV1.class) throw new UpcastingException("The stub reads " + CartOpenedV1.class.getName() + " only");
        return type.cast(new CartOpenedV1(guid(json, "CartId"), guid(json, "ClientId")));
    }

    @Override
    public String json() {
        jsonReads++;
        return json;
    }

    /** The Guid member of a JSON object as this stub writes it. */
    static UUID guid(String json, String member) {
        var matcher = Pattern.compile("\"" + member + "\":\"([0-9a-f-]{36})\"").matcher(json);
        if (!matcher.find()) throw new IllegalArgumentException("No member " + member);
        return UUID.fromString(matcher.group(1));
    }
}

record CartOpenedV1(UUID cartId, UUID clientId) {}

record CartOpenedV2(UUID cartId, UUID clientId, String status) {}
