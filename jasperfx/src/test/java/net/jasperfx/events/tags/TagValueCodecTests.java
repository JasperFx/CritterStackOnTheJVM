package net.jasperfx.events.tags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** JasperFx's {@code EventTests/Tags/TagValueCodecTests.cs} and {@code TagValueStringifierTests.cs}. */
class TagValueCodecTests {
    private static final LocalDate THE_DAY = LocalDate.of(2026, 12, 17);

    private static <T> T under(String locale, Supplier<T> action) {
        var before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag(locale));
        try {
            return action.get();
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void the_supported_value_types() {
        assertEquals(List.of(String.class, UUID.class, Integer.class, Long.class, Short.class, LocalDate.class), TagValueCodec.supportedValueTypes());
        assertTrue(TagValueCodec.isSupportedValueType(int.class));
    }

    @ParameterizedTest
    @ValueSource(classes = {LocalDateTime.class, Instant.class, LocalTime.class, BigDecimal.class, TagTestTypes.BookingDay.class})
    void other_types_are_not_supported(Class<?> type) {
        assertFalse(TagValueCodec.isSupportedValueType(type));
    }

    @Test
    void a_date_is_yyyy_mm_dd() {
        assertEquals("2026-12-17", TagValueCodec.format(THE_DAY));
        assertEquals("0999-05-01", TagValueCodec.format(LocalDate.of(999, 5, 1)));
    }

    /** The JVM's own: .NET has no such date, so no store can hold it as one. */
    @Test
    void a_date_outside_of_the_years_1_to_9999_is_refused() {
        assertThrows(IllegalArgumentException.class, () -> TagValueCodec.format(LocalDate.of(10000, 1, 1)));
        assertThrows(IllegalArgumentException.class, () -> TagValueCodec.format(LocalDate.of(0, 12, 31)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"de-DE", "ar-SA", "th-TH-u-ca-buddhist-nu-thai", "fa-IR", "sv-SE"})
    void a_date_does_not_change_with_the_culture_or_its_calendar(String culture) {
        assertEquals("2026-12-17", under(culture, () -> TagValueCodec.format(THE_DAY)));
        assertEquals(THE_DAY, under(culture, () -> TagValueCodec.parse("2026-12-17", LocalDate.class)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"de-DE", "ar-SA", "th-TH-u-ca-buddhist-nu-thai", "fa-IR", "sv-SE"})
    void a_negative_number_does_not_change_with_the_culture(String culture) {
        for (Object value : List.of(-42, -42L, (short) -42)) assertEquals("-42", under(culture, () -> TagValueCodec.format(value)));
        assertEquals(-42, under(culture, () -> TagValueCodec.parse("-42", Integer.class)));
    }

    @Test
    void a_guid_is_lowercase_and_hyphenated() {
        assertEquals("0a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9", TagValueCodec.format(UUID.fromString("0A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9")));
    }

    static Stream<Object> roundTrips() {
        return Stream.of("Student-1", UUID.fromString("0a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9"), -42, Long.MIN_VALUE, Short.MAX_VALUE,
            LocalDate.of(1, 1, 1), LocalDate.of(9999, 12, 31), LocalDate.of(2024, 2, 29));
    }

    @ParameterizedTest
    @MethodSource("roundTrips")
    void every_supported_value_round_trips(Object value) {
        assertEquals(value, TagValueCodec.parse(TagValueCodec.format(value), value.getClass()));
        assertEquals(value, TagValueCodec.tryParse(TagValueCodec.format(value), value.getClass()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"12/17/2026", "2026-12-17T00:00:00", "17.12.2026", "2026-13-01"})
    void only_the_canonical_date_text_parses(String text) {
        assertNull(TagValueCodec.tryParse(text, LocalDate.class));
        assertThrows(IllegalArgumentException.class, () -> TagValueCodec.parse(text, LocalDate.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"99999999999", "x", "", "1.5", "+1"})
    void a_text_that_is_no_number_of_the_type_does_not_parse(String text) {
        assertNull(TagValueCodec.tryParse(text, int.class));
    }

    @Test
    void parsing_an_unsupported_type_is_refused() {
        assertThrows(IllegalArgumentException.class, () -> TagValueCodec.parse("1.5", BigDecimal.class));
        assertNull(TagValueCodec.tryParse("1.5", BigDecimal.class));
    }

    @Test
    void null_is_refused() {
        assertThrows(NullPointerException.class, () -> TagValueCodec.format(null));
    }
}
