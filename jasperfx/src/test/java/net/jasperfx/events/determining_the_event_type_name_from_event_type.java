package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * EventTests/determining_the_event_type_name_from_event_type.cs. The {@code Foo<string>} case is not ported: the JVM
 * erases a generic event type's argument, so {@code Foo<String>} is just {@code Foo} at runtime.
 */
class determining_the_event_type_name_from_event_type {
    static Stream<Arguments> classic() {
        return Stream.of(
                Arguments.of(AEvent.class, "a_event"),
                Arguments.of(GroupEvents.Created.class, "created"),
                Arguments.of(UserEvents.Created.class, "created"));
    }

    static Stream<Arguments> smarter() {
        return Stream.of(
                Arguments.of(AEvent.class, "a_event"),
                Arguments.of(GroupEvents.Created.class, "group_events.created"),
                Arguments.of(UserEvents.Created.class, "user_events.created"));
    }

    @ParameterizedTest
    @MethodSource("classic")
    void the_name_in_normal_mode_should_be(Class<?> eventType, String eventTypeName) {
        assertEquals(eventTypeName, EventTypeNames.forType(eventType));
    }

    @ParameterizedTest
    @MethodSource("classic")
    void the_name_in_normal_mode_should_be_2(Class<?> eventType, String eventTypeName) {
        assertEquals(eventTypeName, EventTypeNames.forType(eventType, EventNamingStyle.CLASSIC_TYPE_NAME));
    }

    @ParameterizedTest
    @MethodSource("smarter")
    void the_name_in_smarter_mode_should_be(Class<?> eventType, String eventTypeName) {
        assertEquals(eventTypeName, EventTypeNames.smarter(eventType));
    }
}
