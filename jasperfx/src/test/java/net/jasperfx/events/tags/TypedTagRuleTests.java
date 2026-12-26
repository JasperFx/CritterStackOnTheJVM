package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.EventTag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * JasperFx's {@code EventTests/Tags/TypedTagRuleTests.cs}. On the JVM the tag type is an argument, so C#'s facts about
 * which generic overload a lambda binds to have no twin.
 */
class TypedTagRuleTests {
    interface ITypedRuleEvent { UUID course(); }
    record TypedRuleEnrolled(UUID course, UUID student, UUID term) implements ITypedRuleEvent {}
    record TypedRuleDropped(UUID course) implements ITypedRuleEvent {}
    abstract static class TypedRuleBase { abstract UUID owner(); }
    static class TypedRuleRegistered extends TypedRuleBase {
        private final UUID student;
        TypedRuleRegistered(UUID student) { this.student = student; }
        @Override UUID owner() { return student; }
    }

    private static final UUID COURSE = UUID.randomUUID();
    private static final UUID STUDENT = UUID.randomUUID();
    private static final UUID TERM = UUID.randomUUID();

    private final EventRegistry theRegistry = new EventRegistry();

    @BeforeEach
    void setUp() { registerTagTypes(theRegistry); }

    private static void registerTagTypes(EventRegistry registry) {
        registry.registerTagType(DcbStudentId.class, "student");
        registry.registerTagType(DcbCourseId.class, "course");
        registry.registerTagType(DcbTermId.class, "term");
    }

    private EventTagRule lastRule() { return theRegistry.tagRules().get(theRegistry.tagRules().size() - 1); }

    @Test
    void a_rule_records_the_tag_type_it_names() {
        theRegistry.tagWith(TypedRuleEnrolled.class, e -> new DcbCourseId(e.course()));
        assertNull(lastRule().tagType());
        assertEquals(TypedRuleEnrolled.class, lastRule().eventType());

        theRegistry.tagWith(TypedRuleEnrolled.class, DcbCourseId.class, e -> new DcbCourseId(e.course()));
        assertEquals(DcbCourseId.class, lastRule().tagType());
    }

    @Test
    void an_object_tag_type_declares_nothing() {
        theRegistry.tagWith(TypedRuleEnrolled.class, Object.class, e -> new DcbCourseId(e.course()));
        assertNull(lastRule().tagType());
        assertTrue(theRegistry.tagTypesFromRules(TypedRuleEnrolled.class).isEmpty());
    }

    @Test
    void the_store_wide_rule_declares_no_event_or_tag_type() {
        theRegistry.tagEventsBy(data -> null);
        assertNull(lastRule().eventType());
        assertNull(lastRule().tagType());
    }

    @Test
    void tag_types_from_rules_honour_interfaces_and_base_types_in_registration_order() {
        theRegistry.tagWith(ITypedRuleEvent.class, DcbCourseId.class, e -> new DcbCourseId(e.course()));
        theRegistry.tagWith(TypedRuleEnrolled.class, DcbTermId.class, e -> e.term() == null ? null : new DcbTermId(e.term()));
        theRegistry.tagWith(TypedRuleEnrolled.class, DcbCourseId.class, e -> new DcbCourseId(e.course()));
        theRegistry.tagWith(TypedRuleBase.class, DcbStudentId.class, e -> new DcbStudentId(e.owner()));
        theRegistry.tagWith(TypedRuleEnrolled.class, e -> new DcbStudentId(e.student()));
        theRegistry.tagEventsBy(data -> data instanceof TypedRuleEnrolled e ? List.of(new DcbStudentId(e.student())) : null);

        assertEquals(List.of(DcbCourseId.class, DcbTermId.class), theRegistry.tagTypesFromRules(TypedRuleEnrolled.class));
        assertEquals(List.of(DcbCourseId.class), theRegistry.tagTypesFromRules(TypedRuleDropped.class));
        assertEquals(List.of(DcbStudentId.class), theRegistry.tagTypesFromRules(TypedRuleRegistered.class));
        assertTrue(theRegistry.tagTypesFromRules(DcbPlainEvent.class).isEmpty());
    }

    @Test
    void tag_types_from_rules_is_empty_without_rules() {
        assertTrue(theRegistry.tagTypesFromRules(TypedRuleEnrolled.class).isEmpty());
    }

    private static List<EventTag> tagsOf(Consumer<EventRegistry> rules, Object data) {
        var registry = new EventRegistry();
        registerTagTypes(registry);
        rules.accept(registry);
        return registry.buildEvent(data).tags();
    }

    @Test
    void a_typed_rule_tags_exactly_like_an_untyped_one() {
        Consumer<EventRegistry> untyped = r -> {
            r.tagWith(ITypedRuleEvent.class, e -> new DcbCourseId(e.course()));
            r.tagWith(TypedRuleEnrolled.class, e -> e.term() == null ? null : new DcbTermId(e.term()));
            r.tagWith(TypedRuleBase.class, e -> new DcbStudentId(e.owner()));
        };
        Consumer<EventRegistry> typed = r -> {
            r.tagWith(ITypedRuleEvent.class, DcbCourseId.class, e -> new DcbCourseId(e.course()));
            r.tagWith(TypedRuleEnrolled.class, DcbTermId.class, e -> e.term() == null ? null : new DcbTermId(e.term()));
            r.tagWith(TypedRuleBase.class, DcbStudentId.class, e -> new DcbStudentId(e.owner()));
        };
        var events = List.of(new TypedRuleEnrolled(COURSE, STUDENT, TERM), new TypedRuleEnrolled(COURSE, STUDENT, null),
            new TypedRuleDropped(COURSE), new TypedRuleRegistered(STUDENT), new DcbPlainEvent("untouched"));

        for (var data : events) assertEquals(tagsOf(untyped, data), tagsOf(typed, data), data.toString());

        assertEquals(List.of(new EventTag(DcbCourseId.class, new DcbCourseId(COURSE)), new EventTag(DcbTermId.class, new DcbTermId(TERM))),
            tagsOf(typed, events.get(0)));
        assertEquals(List.of(new EventTag(DcbCourseId.class, new DcbCourseId(COURSE))), tagsOf(typed, events.get(1)));
        assertNull(tagsOf(typed, events.get(4)));
    }

    @Test
    void an_explicit_tag_still_wins_over_a_typed_rule() {
        var claimed = new DcbCourseId(UUID.randomUUID());
        theRegistry.tagWith(ITypedRuleEvent.class, DcbCourseId.class, e -> new DcbCourseId(e.course()));
        var e = Event.of(new TypedRuleDropped(COURSE)).withTag(claimed);
        theRegistry.applyEventTags(e);
        assertEquals(List.of(new EventTag(DcbCourseId.class, claimed)), e.tags());
    }

    @Test
    void a_typed_rule_producing_an_unregistered_tag_type_throws_as_the_untyped_one_does() {
        theRegistry.tagWith(DcbPlainEvent.class, DcbUnregisteredId.class, e -> new DcbUnregisteredId(UUID.randomUUID()));
        var message = assertThrows(IllegalStateException.class, () -> theRegistry.buildEvent(new DcbPlainEvent("x"))).getMessage();
        assertTrue(message.contains("not a registered tag type"), message);
    }
}
