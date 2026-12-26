package net.jasperfx.events.tags;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.DcbTag;
import net.jasperfx.projections.AggregateProjection;
import net.jasperfx.events.daemon.AggregationScope;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.ProjectionLifecycle;

/** The types of JasperFx's {@code EventTests/Tags}, under their names. */
final class TagTestTypes {
    private TagTestTypes() {}

    record StudentId(String value) {}
    record CourseId(String value) {}
    record InvoiceId(UUID value) {}
    record TwoPropertyId(UUID value, String label) {}
    static class Student {}

    record EnrolleeId(UUID value) {}
    record EUTaxId(String value) {}
    record SSNumber(String value) {}
    record TwoPropertyTagId(UUID value, String label) {}
    static class Enrollment {}

    record BookingDay(LocalDate value) {}

    record DcbStudentId(UUID value) {}
    record DcbCourseId(UUID value) {}
    record DcbTermId(UUID value) {}
    record DcbUnregisteredId(UUID value) {}
    record DcbRosterUpdated(@DcbTag DcbStudentId student, @DcbTag DcbCourseId course, String note) {}
    record DcbTermNoted(@DcbTag DcbTermId term, String note) {}

    abstract static class DcbCourseEvent {
        @DcbTag final DcbCourseId course;
        DcbCourseEvent(DcbCourseId course) { this.course = course; }
    }

    static class DcbSeatReserved extends DcbCourseEvent {
        @DcbTag final DcbStudentId student;
        DcbSeatReserved(DcbCourseId course, DcbStudentId student) { super(course); this.student = student; }
    }

    record DcbCoursesMerged(@DcbTag DcbCourseId from, @DcbTag DcbCourseId into) {}

    static class DcbFieldTagged {
        @DcbTag public DcbStudentId student;
        @DcbTag DcbCourseId course;
    }

    /** A getter alone, which is how a class with a computed member names a tag. */
    static class GetterTagged {
        @DcbTag public DcbCourseId getCourse() { return new DcbCourseId(new UUID(0, 1)); }
    }

    static class StaticTagged {
        @DcbTag static DcbCourseId course = new DcbCourseId(new UUID(0, 1));
    }

    static class ParameterTagged {
        @DcbTag DcbCourseId course(int number) { return new DcbCourseId(new UUID(0, number)); }
    }

    /** A member erased to what the tag wraps, as a Kotlin value class is. */
    record ErasedTagged(@DcbTag(DcbStudentId.class) UUID student) {}
    record WronglyErased(@DcbTag(DcbStudentId.class) String student) {}

    record DcbUnregisteredMember(@DcbTag DcbUnregisteredId section) {}
    record DcbPlainEvent(String text) {}
    record DcbWrapped<T>(@DcbTag DcbCourseId course, T payload) {}

    record DiscoveredRoomNumber(int value) {}
    record DiscoveredGuestId(UUID value) {}
    record DiscoveredStayDay(LocalDate value) {}
    record DiscoveredPrice(BigDecimal value) {}
    record DiscoveredRoomBooked(@DcbTag DiscoveredRoomNumber room, @DcbTag DiscoveredGuestId guest, @DcbTag DiscoveredStayDay day) {}
    record DiscoveredRoomPriced(@DcbTag DiscoveredRoomNumber room, @DcbTag DiscoveredPrice price) {}
    record DiscoveredRawTagged(@DcbTag UUID raw) {}
    record DiscoveredCheckedOut(@DcbTag DiscoveredRoomNumber room) {}
    static class DiscoveredRoom {}
    static class DiscoveredEnrollment {}
    static class DiscoveredRoster {}
    record NotAWrapper(UUID first, UUID second) {}

    /** What discovery reads off a projection: its identity, its aggregate and its event types. */
    static AggregateProjection projectionOf(Class<?> aggregateType, Class<?> identityType, Class<?>... eventTypes) {
        return new AggregateProjection() {
            @Override public Class<?> identityType() { return identityType; }
            @Override public Class<?> aggregateType() { return aggregateType; }
            @Override public ProjectionLifecycle lifecycle() { return ProjectionLifecycle.INLINE; }
            @Override public AggregationScope scope() { return AggregationScope.SINGLE_STREAM; }
            @Override public int version() { return 1; }
            @Override public List<Class<?>> allEventTypes() { return List.of(eventTypes); }
            @Override public AsyncOptions options() { return new AsyncOptions(); }
        };
    }
}
