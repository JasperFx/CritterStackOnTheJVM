package net.jasperfx.marten.testing.membertypes;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The JVM twins, as Java records, of the .NET fixture of every supported member type (#31:
 * interop/dotnet/MartenInterop/MemberTypes.cs). Plain Java: records, Java enums, a sealed interface, arrays. The
 * Kotlin twins are in MemberTypes.kt; change the three together.
 */
public final class JavaMemberTypes {
    private JavaMemberTypes() {}

    /**
     * .NET's {@code TaskPriority { Low, Normal, High }}, in Java's spelling. A constant is stored by the name it is
     * declared with, so each one is given its .NET name: that is what a .NET store holds for an enum stored as a
     * string and for a dictionary key. The Kotlin twin declares the constants in .NET's spelling instead.
     */
    public enum Priority {
        @JsonProperty("Low") LOW,
        @JsonProperty("Normal") NORMAL,
        @JsonProperty("High") HIGH,
    }

    /** .NET's {@code OrderStatus { New, InProgress, OnHold }}. */
    public enum Status {
        @JsonProperty("New") NEW,
        @JsonProperty("InProgress") IN_PROGRESS,
        @JsonProperty("OnHold") ON_HOLD,
    }

    /** Component names that are not plain camel case: each is stored as declared. Not part of the .NET fixture. */
    public record OddNames(int xCoordinate, int aBTest, boolean isOpen) {}

    public record Money(BigDecimal amount, String currency) {}

    public record LineItem(String sku, int quantity, Money price, Status status) {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "$type")
    @JsonSubTypes({@JsonSubTypes.Type(value = Circle.class, name = "circle"), @JsonSubTypes.Type(value = Rectangle.class, name = "rectangle")})
    public sealed interface Figure permits Circle, Rectangle {}

    public record Circle(double radius) implements Figure {}

    public record Rectangle(double width, double height) implements Figure {}

    /** The event of every supported member type; the same simple name, so the same alias, as the .NET twin. */
    public record MemberTypesRecorded(
        String text,
        char letter,
        String unicode,
        String noText,
        @JsonProperty("explicit_name") String renamed,

        boolean flag,
        boolean off,
        boolean isActive,
        short tinyNumber,
        byte signedTiny,
        short smallNumber,
        int number,
        long bigNumber,
        long lowestNumber,
        BigInteger unsigned,
        BigInteger huge,
        Integer noNumber,
        Integer maybeNumber,

        float ratio,
        double measure,
        double wholeMeasure,
        BigDecimal price,
        float[] floats,
        List<Double> doubles,
        BigDecimal[] decimals,

        UUID identifier,
        UUID emptyIdentifier,
        UUID noIdentifier,

        Priority priority,
        Status status,
        Priority noPriority,
        Status maybeStatus,
        Status[] statuses,

        OffsetDateTime offsetMoment,
        OffsetDateTime utcOffsetMoment,
        OffsetDateTime negativeOffsetMoment,
        OffsetDateTime noMoment,
        Instant utcMoment,
        Instant wholeUtcMoment,
        LocalDateTime localMoment,
        LocalDate day,
        LocalTime timeOfDay,
        LocalTime wholeTimeOfDay,
        Duration elapsed,
        Duration shortElapsed,
        Duration negativeElapsed,

        byte[] payload,
        byte[] emptyPayload,
        URI link,

        String[] labels,
        List<Integer> numbers,
        List<LineItem> items,
        Set<String> tags,
        int[][] grid,
        List<String> empty,
        List<String> noList,
        List<Integer> sparse,

        Map<String, Integer> counts,
        Map<String, Money> prices,
        Map<UUID, String> byId,
        Map<Priority, Integer> byPriority,
        Map<Integer, String> byNumber,
        Map<String, Object> extra,

        Money total,
        Money noMoney,
        Figure outline,
        List<Figure> figures
    ) {}

    /** The document twin: stored in {@code mt_doc_membertypesdocument}. */
    public record MemberTypesDocument(UUID id, String name, int revision, MemberTypesRecorded members) {}

    public static final UUID IDENTIFIER = UUID.fromString("7f0a3b52-9c1d-4e6f-8a2b-0c4d5e6f7a8b");

    /** The .NET fixture's {@code MemberTypeData.Matrix()}, value for value. */
    public static MemberTypesRecorded matrix() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("open", 3);
        counts.put("closed", 1);
        Map<String, Money> prices = new LinkedHashMap<>();
        prices.put("list", new Money(new BigDecimal("20.00"), "EUR"));
        prices.put("sale", new Money(new BigDecimal("15.5"), "EUR"));
        Map<Priority, Integer> byPriority = new LinkedHashMap<>();
        byPriority.put(Priority.HIGH, 1);
        byPriority.put(Priority.LOW, 2);
        Map<Integer, String> byNumber = new LinkedHashMap<>();
        byNumber.put(7, "seven");
        byNumber.put(-1, "minus one");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("s", "text");
        extra.put("n", 2);
        extra.put("big", 9_007_199_254_740_993L);
        extra.put("d", 1.5);
        extra.put("b", true);
        extra.put("nil", null);
        extra.put("list", List.of(1, "two"));
        extra.put("nested", Map.of("k", "v"));

        return new MemberTypesRecorded(
            "plain text",
            'x',
            MemberTypeData.UNICODE,
            null,
            "renamed",

            true,
            false,
            true,
            (short) 200,
            (byte) -7,
            (short) -12345,
            Integer.MAX_VALUE,
            9_007_199_254_740_993L,
            Long.MIN_VALUE,
            new BigInteger("18446744073709551615"),
            new BigInteger("123456789012345678901234567890"),
            null,
            42,

            0.1f,
            0.75,
            3.0,
            new BigDecimal("12.50"),
            new float[] {
                0f, 1f, 0.1f, 2.5f, 9999999f, 1e7f, 16777216f, 123456789f, 1e8f, 1e9f, 1e10f, 0.001f, 0.0001f, 1e-5f,
                Float.MAX_VALUE, Float.MIN_VALUE, -3.5f,
            },
            List.of(
                0.0, -0.0, 1.0, 3.0, 0.1, 1.0 / 3.0, 0.001, 0.00015, 0.0001, 0.00001, 0.000015, 1.5e-7, 1e14, 1e15, 1e16, 1e17,
                123456789012345678.0, 123456789012345680000.0, 1e21, 1e22, 1e23, Double.MAX_VALUE, Double.MIN_VALUE, -2.5),
            new BigDecimal[] {
                new BigDecimal("12.50"), new BigDecimal("100"), new BigDecimal("0.000"), new BigDecimal("79228162514264337593543950335"),
                new BigDecimal("0.0000000000000000000000000001"), new BigDecimal("-1.5"),
            },

            IDENTIFIER,
            new UUID(0L, 0L),
            null,

            Priority.HIGH,
            Status.IN_PROGRESS,
            null,
            Status.ON_HOLD,
            new Status[] {Status.NEW, Status.IN_PROGRESS},

            OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 123_000_000, ZoneOffset.ofHours(2)),
            OffsetDateTime.of(2025, 12, 31, 23, 59, 58, 123_456_700, ZoneOffset.UTC),
            OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutes(-5, -30)),
            null,
            Instant.parse("2026-03-04T05:06:07.120Z"),
            Instant.parse("2026-01-01T00:00:00Z"),
            LocalDateTime.of(2026, 3, 4, 5, 6, 0),
            LocalDate.of(2026, 3, 9),
            LocalTime.of(13, 14, 15, 16_000_000),
            LocalTime.of(8, 30, 0),
            Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4).plusMillis(5),
            Duration.ofSeconds(30),
            Duration.ofDays(1).plusMillis(1).negated(),

            new byte[] {0, 1, 2, (byte) 253, (byte) 254, (byte) 255},
            new byte[0],
            URI.create("https://example.com/orders/42?expand=lines#top"),

            new String[] {"jvm", "interop"},
            List.of(3, 1, 2),
            List.of(
                new LineItem("SKU-1", 2, new Money(new BigDecimal("9.99"), "EUR"), Status.NEW),
                new LineItem("SKU-2", 1, new Money(new BigDecimal("100"), "USD"), Status.ON_HOLD)),
            new LinkedHashSet<>(List.of("a", "b")),
            new int[][] {{1, 2}, {3}},
            List.of(),
            null,
            new ArrayList<>(Arrays.asList(1, null, 3)),

            counts,
            prices,
            Map.of(IDENTIFIER, "matrix"),
            byPriority,
            byNumber,
            extra,

            new Money(new BigDecimal("112.49"), "EUR"),
            null,
            new Circle(1.5),
            List.of(new Rectangle(2.0, 3.5), new Circle(1.0)));
    }

    /** The .NET fixture's {@code MemberTypeData.Document(id)}. */
    public static MemberTypesDocument document(UUID id) {
        return new MemberTypesDocument(id, "member types", 3, matrix());
    }
}
