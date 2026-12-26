package net.jasperfx.events;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * A position in an event store that can be handed across a process boundary as text: the database, the tenant
 * partition and the sequence. JasperFx's {@code EventStorePosition}, with its text form
 * {@code {database}/{tenant}/{sequence}}, each of the two names percent-encoded and empty when null.
 */
public record EventStorePosition(String databaseIdentifier, String tenantId, long sequence) {
    private static final char SEPARATOR = '/';

    @Override
    public String toString() {
        return encode(databaseIdentifier) + SEPARATOR + encode(tenantId) + SEPARATOR + sequence;
    }

    /**
     * Reads a position from its text.
     *
     * @throws IllegalArgumentException when the text is not a position
     */
    public static EventStorePosition parse(String text) {
        var position = tryParse(text);
        if (position != null) return position;
        throw new IllegalArgumentException(
            "'" + text + "' is not an event store position. The expected form is '{database}/{tenant}/{sequence}'.");
    }

    /** Reads a position from its text, or returns null when the text is not one. */
    public static EventStorePosition tryParse(String text) {
        if (text == null || text.isBlank()) return null;

        var parts = text.split(String.valueOf(SEPARATOR), -1);
        if (parts.length != 3) return null;

        var digits = parts[2];
        if (digits.isEmpty()) return null;
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        long sequence;
        try {
            sequence = Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return null;
        }

        try {
            return new EventStorePosition(decode(parts[0]), decode(parts[1]), sequence);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // .NET's Uri.EscapeDataString leaves the unreserved characters of RFC 3986 alone and writes a space as %20.
    private static String encode(String value) {
        if (value == null) return "";
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    private static String decode(String value) {
        if (value.isEmpty()) return null;
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
