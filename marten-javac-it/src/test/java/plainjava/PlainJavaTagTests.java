package plainjava;

import net.jasperfx.events.DcbConcurrencyException;
import net.jasperfx.events.DcbTag;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventQuery;
import net.jasperfx.events.EventTag;
import net.jasperfx.events.PagedEvents;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.tags.EventBoundary;
import net.jasperfx.events.tags.EventTagQuery;
import net.jasperfx.events.tags.TagValuePage;
import net.jasperfx.events.tags.TagValueQuery;
import net.jasperfx.events.tags.TagValueSummary;
import net.jasperfx.marten.BatchResult;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QueryBatch;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.DcbConflictScope;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.SingleStreamProjection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #51, the Java path: plain Java (javac, no Kotlin compiler and no annotation processor) declares tag types as records,
 * tags events by hand, by an annotated component and by a rule, and reads by tags, alone, in a batch and through an
 * {@link EventQuery}, decides on what it read through {@code fetchForWritingByTags}, with a tag that names the stream
 * too, and lists the values of a tag type. What is folded from tagged events is an explicit {@code evolve}.
 */
class PlainJavaTagTests {
    public record StudentId(UUID value) {}
    public record CourseCode(String value) {}
    public record ExamDay(LocalDate value) {}
    /** Wraps two values, so the store is told how to read it. */
    public record Room(String building, int number) {}

    public record Enrolled(String name) {}
    public record Dropped(String reason) {}
    public record Examined(@DcbTag StudentId student, @DcbTag ExamDay day, int grade) {}
    public record Seated(String building, int number) {}

    /** A decision's state: no id, because no stream is its. */
    public static class Enrollment {
        public int enrolled;
        public int dropped;
    }

    public static class EnrollmentProjection extends SingleStreamProjection<Enrollment, UUID, Object> {
        @Override
        public Enrollment evolve(Enrollment snapshot, UUID id, EventEnvelope<?> event) {
            Enrollment enrollment = snapshot == null ? new Enrollment() : snapshot;
            switch (event.data()) {
                case Enrolled e -> enrollment.enrolled++;
                case Dropped e -> enrollment.dropped++;
                default -> { }
            }
            return enrollment;
        }
    }

    private static DocumentStore store;

    private static PGSimpleDataSource dataSource() {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String database = System.getenv("SPIKE_DATABASE") == null || System.getenv("SPIKE_DATABASE").isBlank() ? "spike" : System.getenv("SPIKE_DATABASE");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000");
        return ds;
    }

    @BeforeAll
    static void buildTheStore() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_tags cascade");
            statement.execute("drop schema if exists plain_java_tag_streams cascade");
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_tags")
            .events(events -> events
                .addEventTypes(List.of(Enrolled.class, Dropped.class, Examined.class, Seated.class))
                .registerTagType(StudentId.class, "student")
                .registerTagType(CourseCode.class, "course", type -> type.forAggregate(Enrollment.class))
                .registerTagType(Room.class, String.class, room -> room.building() + "/" + room.number(), "room")
                .tagWith(Seated.class, Room.class, e -> new Room(e.building(), e.number()))
                .dcbConflictScope(DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE))
            .projections(projections -> projections.add(new EnrollmentProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
    }

    @AfterAll
    static void closeTheStore() {
        store.close();
    }

    @Test
    void events_are_tagged_by_hand_and_read_by_their_tags() {
        StudentId student = new StudentId(UUID.randomUUID());
        CourseCode course = new CourseCode("MATH-" + UUID.randomUUID());
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().append(UUID.randomUUID(), session.getEvents().buildEvent(new Enrolled("Ann")).withTag(student).withTag(course));
            session.getEvents().append(UUID.randomUUID(), session.getEvents().buildEvent(new Dropped("moved away")).withTags(List.of(student, course)));
            session.getEvents().append(UUID.randomUUID(), session.getEvents().buildEvent(new Enrolled("Bea")).withTag(course));
            session.saveChanges();
        }

        try (QuerySession session = store.querySession()) {
            EventTagQuery byStudent = EventTagQuery.forTag(student);
            assertEquals(2, session.getEvents().queryByTags(byStudent).size());
            assertEquals(3, session.getEvents().queryByTags(new EventTagQuery().or(student).or(course)).size());
            assertEquals(2, session.getEvents().queryByTags(new EventTagQuery().or(course).andEventsOfType(Enrolled.class)).size());

            List<? extends EventEnvelope<?>> tagged = session.getEvents().queryByTags(new EventTagQuery().or(Dropped.class, course), true);
            assertEquals(List.of(student, course), tagged.getFirst().tags().stream().map(EventTag::value).toList());

            Enrollment enrollment = session.getEvents().aggregateByTags(Enrollment.class, EventTagQuery.forTag(course));
            assertEquals(2, enrollment.enrolled);
            assertEquals(1, enrollment.dropped);
            assertNull(session.getEvents().aggregateByTags(Enrollment.class, EventTagQuery.forTag(new StudentId(UUID.randomUUID()))));

            assertTrue(session.getEvents().eventsExist(byStudent));
            assertFalse(session.getEvents().eventsExist(EventTagQuery.forTag(new CourseCode("none"))));

            QueryBatch batch = session.createBatchQuery();
            var events = batch.getEvents().queryByTags(byStudent);
            BatchResult<Enrollment> folded = batch.getEvents().aggregateByTags(Enrollment.class, byStudent);
            BatchResult<Boolean> found = batch.getEvents().eventsExist(byStudent);
            batch.execute();
            assertEquals(2, events.get().size());
            assertEquals(1, folded.get().enrolled);
            assertTrue(found.get());

            PagedEvents page = session.getEvents().queryEvents(EventQuery.builder().tagValue("course", course.value()).includeTags(true).build());
            assertEquals(3, page.totalCount());
            assertEquals(2, session.getEvents().queryEvents(EventQuery.builder().tagConditions(byStudent).build()).totalCount());
        }
    }

    @Test
    void a_decision_on_the_events_of_a_tag_is_saved_or_loses_to_another() {
        StudentId student = new StudentId(UUID.randomUUID());
        CourseCode course = new CourseCode("ART-" + UUID.randomUUID());
        EventTagQuery seats = EventTagQuery.forTag(course).andEventsOfType(Enrolled.class, Dropped.class);
        try (DocumentSession session = store.lightweightSession()) {
            EventBoundary<Enrollment> boundary = session.getEvents().fetchForWritingByTags(Enrollment.class, seats);
            assertNull(boundary.aggregate());
            assertEquals(0, boundary.lastSeenSequence());
            boundary.appendMany(session.getEvents().buildEvent(new Enrolled("Ann")).withTags(List.of(student, course)),
                session.getEvents().buildEvent(new Enrolled("Bea")).withTag(course));
            session.saveChanges();
        }

        try (DocumentSession session = store.lightweightSession(); DocumentSession other = store.lightweightSession()) {
            QueryBatch batch = session.createBatchQuery();
            BatchResult<EventBoundary<Enrollment>> fetched = batch.getEvents().fetchForWritingByTags(Enrollment.class, seats);
            BatchResult<Boolean> known = batch.getEvents().eventsExist(EventTagQuery.forTag(student));
            batch.execute();
            EventBoundary<Enrollment> boundary = fetched.get();
            assertEquals(2, boundary.aggregate().enrolled);
            assertEquals(2, boundary.events().size());
            assertTrue(known.get());

            other.getEvents().append(UUID.randomUUID(), other.getEvents().buildEvent(new Dropped("moved away")).withTag(course));
            other.saveChanges();

            boundary.appendOne(session.getEvents().buildEvent(new Enrolled("Cal")).withTag(course));
            DcbConcurrencyException lost = assertThrows(DcbConcurrencyException.class, session::saveChanges);
            assertEquals(boundary.lastSeenSequence(), lost.getLastSeenSequence());
            assertEquals(List.of(course), lost.getConflictingTags().stream().map(EventTag::value).toList());
            assertEquals("dropped", lost.getConflictingEventType());
            assertTrue(lost.getConflictingSequence() > lost.getLastSeenSequence());
        }

        try (QuerySession session = store.querySession()) {
            assertEquals(3, session.getEvents().queryByTags(EventTagQuery.forTag(course)).size());
        }
    }

    @Test
    void a_record_component_and_a_rule_tag_an_event() {
        StudentId student = new StudentId(UUID.randomUUID());
        ExamDay day = new ExamDay(LocalDate.of(2027, 6, 1));
        String building = "Hall " + UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().append(UUID.randomUUID(), new Examined(student, day, 5), new Seated(building, 12));
            session.saveChanges();
        }

        try (QuerySession session = store.querySession()) {
            assertEquals(new Examined(student, day, 5), session.getEvents().queryByTags(EventTagQuery.forTag(student)).getFirst().data());
            assertTrue(session.getEvents().eventsExist(EventTagQuery.forTag(day)), "the tag type found on a component of an event");
            assertEquals(new Seated(building, 12), session.getEvents().queryByTags(EventTagQuery.forTag(new Room(building, 12))).getFirst().data());
            assertFalse(session.getEvents().eventsExist(EventTagQuery.forTag(new Room(building, 13))));
        }
    }

    /** A store of string keys whose course is the key of the stream an event goes to. */
    @Test
    void a_tag_names_the_stream_of_a_decision() {
        try (DocumentStore rooms = StoreOptions.builder(dataSource())
                .databaseSchemaName("plain_java_tag_streams")
                .events(events -> events
                    .streamIdentity(StreamIdentity.AS_STRING)
                    .addEventTypes(List.of(Enrolled.class, Dropped.class))
                    .registerTagType(CourseCode.class, "course", type -> type.asStreamIdentity(true))
                    .registerTagType(ExamDay.class, "day"))
                .projections(projections -> projections.add(new EnrollmentProjection(), ProjectionLifecycle.LIVE))
                .buildStore()) {
            CourseCode course = new CourseCode("LAW-" + UUID.randomUUID());
            ExamDay day = new ExamDay(LocalDate.of(2027, 6, 2));
            for (String name : List.of("Ann", "Bea")) {
                try (DocumentSession session = rooms.lightweightSession()) {
                    EventBoundary<Enrollment> boundary = session.getEvents().fetchForWritingByTags(Enrollment.class, EventTagQuery.forTag(course).or(day));
                    boundary.appendOne(session.getEvents().buildEvent(new Enrolled(name)).withTags(List.of(day, course)));
                    session.saveChanges();
                }
            }
            try (QuerySession session = rooms.querySession()) {
                assertEquals(List.of(new Enrolled("Ann"), new Enrolled("Bea")),
                    session.getEvents().fetchStream(course.value()).stream().map(EventEnvelope::data).toList());
            }
        }
    }

    @Test
    void the_values_of_a_tag_type_are_listed_a_page_at_a_time() {
        String prefix = "LIST-" + UUID.randomUUID() + "-";
        try (DocumentSession session = store.lightweightSession()) {
            for (String code : List.of("b", "a", "c", "a")) {
                session.getEvents().append(UUID.randomUUID(), session.getEvents().buildEvent(new Enrolled("Ann")).withTag(new CourseCode(prefix + code)));
            }
            session.saveChanges();
        }

        TagValueQuery query = TagValueQuery.builder("CourseCode").prefix(prefix).pageSize(2).build();
        TagValuePage first = store.getAdvanced().fetchTagValues(query);
        assertEquals(List.of(prefix + "a", prefix + "b"), first.values().stream().map(TagValueSummary::value).toList());
        TagValueSummary twice = first.values().getFirst();
        assertEquals(2, twice.eventCount());
        assertTrue(twice.firstSequence() < twice.lastSequence());

        TagValuePage second = store.getAdvanced().fetchTagValues(query.toBuilder().after(first.nextAfter()).build());
        assertEquals(List.of(prefix + "c"), second.values().stream().map(TagValueSummary::value).toList());
        assertNull(second.nextAfter());

        assertThrows(IllegalArgumentException.class, () -> store.getAdvanced().fetchTagValues(TagValueQuery.of("nothing")));
    }

    @Test
    void a_tag_of_a_type_nobody_registered_is_refused() {
        try (QuerySession session = store.querySession()) {
            String message = assertThrows(IllegalStateException.class, () -> session.getEvents().eventsExist(EventTagQuery.forTag(UUID.randomUUID()))).getMessage();
            assertTrue(message.contains("registerTagType"), message);
        }
    }
}
