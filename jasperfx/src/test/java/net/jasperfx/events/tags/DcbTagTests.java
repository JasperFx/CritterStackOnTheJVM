package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.EventTag;
import net.jasperfx.events.StubEventStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * JasperFx's {@code EventTests/Tags/DcbTagTests.cs}: the {@code @DcbTag} members, the tag rules, and the one place that
 * applies them. The facts about the source generator have no twin: the members are read by reflection, once per class.
 */
class DcbTagTests {
    private static final DcbStudentId STUDENT = new DcbStudentId(UUID.randomUUID());
    private static final DcbCourseId COURSE = new DcbCourseId(UUID.randomUUID());

    private final EventRegistry theRegistry = new EventRegistry();

    @BeforeEach
    void registerTagTypes() {
        theRegistry.registerTagType(DcbStudentId.class, UUID.class, DcbStudentId::value, "student");
        theRegistry.registerTagType(DcbCourseId.class, UUID.class, DcbCourseId::value, "course");
        theRegistry.registerTagType(DcbTermId.class, UUID.class, DcbTermId::value, "term");
    }

    private static EventTag tag(Object value) { return new EventTag(value.getClass(), value); }

    private static List<String> names(Class<?> eventType) {
        return DcbTagMembers.of(eventType).stream().map(DcbTagMembers.DcbTagMember::memberName).toList();
    }

    // ---- reading the members ----

    @Test
    void members_are_read_in_declaration_order() {
        var members = DcbTagMembers.of(DcbRosterUpdated.class);
        assertEquals(List.of("student", "course"), names(DcbRosterUpdated.class));
        assertEquals(DcbStudentId.class, members.get(0).tagType());
        assertEquals(STUDENT, members.get(0).read(new DcbRosterUpdated(STUDENT, COURSE, "x")));
    }

    @Test
    void a_derived_event_reports_its_base_types_members_first() {
        assertEquals(List.of("course", "student"), names(DcbSeatReserved.class));
        assertEquals(DcbCourseEvent.class, DcbTagMembers.of(DcbSeatReserved.class).get(0).declaringType());
    }

    @Test
    void public_and_internal_fields_are_read() {
        assertEquals(List.of("student", "course"), names(DcbFieldTagged.class));
    }

    @Test
    void a_generic_event_type_is_read_by_reflection() {
        var members = DcbTagMembers.of(DcbWrapped.class);
        assertEquals(1, members.size());
        assertEquals(COURSE, members.get(0).read(new DcbWrapped<>(COURSE, 3)));
    }

    @Test
    void an_event_without_members_has_none() {
        assertTrue(DcbTagMembers.of(DcbPlainEvent.class).isEmpty());
        assertTrue(DcbTagMembers.tagTypesOf(DcbPlainEvent.class).isEmpty());
    }

    @Test
    void tag_types_are_listed_once_each() {
        assertEquals(List.of(DcbCourseId.class), DcbTagMembers.tagTypesOf(DcbCoursesMerged.class));
    }

    /** The JVM's own: a getter, and what cannot be read. */
    @Test
    void a_getter_is_read_and_a_static_member_or_one_with_a_parameter_is_refused() {
        assertEquals(List.of("course"), names(GetterTagged.class));
        assertTrue(assertThrows(IllegalStateException.class, () -> DcbTagMembers.of(StaticTagged.class)).getMessage().contains("is static"));
        assertTrue(assertThrows(IllegalStateException.class, () -> DcbTagMembers.of(ParameterTagged.class)).getMessage().contains("takes a parameter"));
    }

    /** The JVM's own: a Kotlin value class member is what it wraps, so the annotation names the tag type. */
    @Test
    void a_member_declared_as_what_the_tag_wraps_names_its_tag_type() {
        assertEquals(List.of(tag(STUDENT)), theRegistry.buildEvent(new ErasedTagged(STUDENT.value())).tags());
        assertNull(theRegistry.buildEvent(new ErasedTagged(null)).tags());
        assertTrue(assertThrows(IllegalStateException.class, () -> DcbTagMembers.of(WronglyErased.class)).getMessage().contains("does not wrap"));
    }

    // ---- applying them ----

    @Test
    void building_an_event_adds_its_declared_tags() {
        assertEquals(List.of(tag(STUDENT), tag(COURSE)), theRegistry.buildEvent(new DcbRosterUpdated(STUDENT, COURSE, "x")).tags());
    }

    @Test
    void a_null_member_adds_no_tag() {
        assertNull(theRegistry.buildEvent(new DcbTermNoted(null, "x")).tags());
        var term = new DcbTermId(UUID.randomUUID());
        assertEquals(List.of(tag(term)), theRegistry.buildEvent(new DcbTermNoted(term, "x")).tags());
    }

    @Test
    void an_explicit_tag_of_the_same_type_wins() {
        var other = new DcbCourseId(UUID.randomUUID());
        var e = Event.of(new DcbRosterUpdated(STUDENT, COURSE, "x")).withTag(other);
        theRegistry.applyEventTags(e);
        assertEquals(List.of(tag(other), tag(STUDENT)), e.tags());
    }

    @Test
    void two_members_of_one_tag_type_both_add_their_value() {
        var into = new DcbCourseId(UUID.randomUUID());
        assertEquals(List.of(tag(COURSE), tag(into)), theRegistry.buildEvent(new DcbCoursesMerged(COURSE, into)).tags());
        assertEquals(List.of(tag(COURSE)), theRegistry.buildEvent(new DcbCoursesMerged(COURSE, COURSE)).tags());
    }

    @Test
    void applying_twice_adds_nothing_the_second_time() {
        var e = theRegistry.buildEvent(new DcbCoursesMerged(COURSE, new DcbCourseId(UUID.randomUUID())));
        var tags = List.copyOf(e.tags());
        theRegistry.applyEventTags(e);
        assertEquals(tags, e.tags());
    }

    @Test
    void a_member_of_an_unregistered_tag_type_throws_whatever_its_value() {
        var message = assertThrows(IllegalStateException.class,
            () -> theRegistry.buildEvent(new DcbUnregisteredMember(new DcbUnregisteredId(UUID.randomUUID())))).getMessage();
        assertTrue(message.contains("DcbUnregisteredMember.section"), message);
        assertTrue(message.contains("not a registered tag type"), message);
        assertTrue(message.contains("registerTagType(DcbUnregisteredId.class, UUID.class, x -> x.value()"), message);
        assertThrows(IllegalStateException.class, () -> theRegistry.buildEvent(new DcbUnregisteredMember(null)));
    }

    @Test
    void an_explicit_tag_of_an_unregistered_type_throws_when_the_event_is_built_again() {
        var e = theRegistry.buildEvent(new DcbPlainEvent("x")).withTag(new DcbUnregisteredId(UUID.randomUUID()));
        assertTrue(assertThrows(IllegalStateException.class, () -> theRegistry.applyEventTags(e)).getMessage()
            .contains("DcbUnregisteredId, which is not a registered tag type"));
    }

    // ---- tag rules ----

    @Test
    void a_rule_tags_the_events_assignable_to_its_type() {
        theRegistry.tagWith(DcbCourseEvent.class, e -> new DcbStudentId(e.course.value()));
        // The declared student member came first, so the rule's student tag is left alone
        assertEquals(List.of(tag(COURSE), tag(STUDENT)), theRegistry.buildEvent(new DcbSeatReserved(COURSE, STUDENT)).tags());
        assertEquals(DcbCourseEvent.class.getName(), theRegistry.tagRules().get(0).description());
    }

    @Test
    void a_rule_returning_null_tags_nothing() {
        theRegistry.tagWith(DcbPlainEvent.class, e -> null);
        assertNull(theRegistry.buildEvent(new DcbPlainEvent("x")).tags());
    }

    @Test
    void the_store_wide_rule_adds_several_tags() {
        theRegistry.tagEventsBy(data -> data instanceof DcbPlainEvent ? List.of(STUDENT, COURSE) : null);
        assertEquals(List.of(tag(STUDENT), tag(COURSE)), theRegistry.buildEvent(new DcbPlainEvent("x")).tags());
        assertNull(theRegistry.buildEvent(new DcbFieldTagged()).tags());
    }

    @Test
    void rules_apply_in_registration_order_and_the_first_tag_of_a_type_wins() {
        var first = new DcbCourseId(UUID.randomUUID());
        theRegistry.tagWith(DcbPlainEvent.class, e -> first);
        theRegistry.tagWith(DcbPlainEvent.class, e -> new DcbCourseId(UUID.randomUUID()));
        assertEquals(List.of(tag(first)), theRegistry.buildEvent(new DcbPlainEvent("x")).tags());
    }

    @Test
    void a_rule_producing_an_unregistered_tag_type_throws() {
        theRegistry.tagWith(DcbPlainEvent.class, e -> new DcbUnregisteredId(UUID.randomUUID()));
        var message = assertThrows(IllegalStateException.class, () -> theRegistry.buildEvent(new DcbPlainEvent("x"))).getMessage();
        assertTrue(message.contains("not a registered tag type"), message);
        assertTrue(message.contains("registerTagType(DcbUnregisteredId.class)"), message);
    }

    @Test
    void a_stub_event_stream_tags_without_a_registry_to_register_with() {
        var stream = new StubEventStream<Object>(null);
        var section = new DcbUnregisteredId(UUID.randomUUID());
        stream.appendOne(new DcbUnregisteredMember(section));
        stream.appendOne(new DcbRosterUpdated(STUDENT, COURSE, "x"));
        assertEquals(List.of(tag(STUDENT), tag(COURSE)), stream.events().get(1).tags());
        assertEquals(List.of(tag(section)), stream.events().get(0).tags());
    }
}
