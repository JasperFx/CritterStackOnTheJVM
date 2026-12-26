package net.jasperfx.interop

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.DcbTag
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.DcbConflictScope
import net.jasperfx.projections.Aggregate
import java.time.LocalDate
import java.util.UUID

// The twins of TagFixtures.cs (#51): one tag type for each value a tag table can hold, events tagged by hand, by their
// members and by a rule, and what a boundary decides on.

data class TagStudent(val value: UUID)
data class TagCourse(val value: String)
data class TagTerm(val value: Int)
data class TagLedger(val value: Long)
data class TagRoom(val value: Short)
data class TagDay(val value: LocalDate)

data class SeatTaken(val who: String)
data class SeatDropped(val who: String)

/** Tagged by its own members. */
data class SeatMoved(val who: String, @field:DcbTag val student: TagStudent, @field:DcbTag val course: TagCourse)

/** Tagged by the shape's rule, with the course it names. */
data class SeatNoted(val who: String, val courseCode: String)

@Aggregate
class SeatRoster {
    var taken: Int = 0
    var dropped: Int = 0
    var moved: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: SeatTaken) { taken++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: SeatDropped) { dropped++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: SeatMoved) { moved++ }
}

/** The JVM store's settings for the shapes `tags…`, as `TagShapes` in the console. */
object TagShapes {
    const val GUIDS = "tags"
    const val GUIDS_QUICK = "tags-quick"
    const val KEYS = "tags-string"
    const val KEYS_QUICK = "tags-string-quick"
    const val CONJOINED = "tags-conjoined"
    const val CONJOINED_KEYS_QUICK = "tags-conjoined-string-quick"
    /** The two settings of `DcbConflictScope` that are not the default. */
    const val BY_VALUE = "tags-by-value"
    const val RECORDING_TYPES = "tags-recording-types"

    /** A tag type that names the stream an event goes to: the student for Guid ids, the course for string keys. */
    const val STREAMS = "tags-streams"
    const val STREAMS_KEYS_QUICK = "tags-streams-string-quick"

    val names: List<String> =
        listOf(GUIDS, GUIDS_QUICK, KEYS, KEYS_QUICK, CONJOINED, CONJOINED_KEYS_QUICK, BY_VALUE, RECORDING_TYPES, STREAMS, STREAMS_KEYS_QUICK)

    fun keyed(shape: String): Boolean = "-string" in shape

    fun conjoined(shape: String): Boolean = "-conjoined" in shape

    fun configure(shape: String, options: StoreOptions.Builder) {
        options.events { events ->
            events.addEventTypes(listOf(SeatTaken::class.java, SeatDropped::class.java, SeatMoved::class.java, SeatNoted::class.java))
            events.registerTagType(TagStudent::class.java, "student") { if (shape == STREAMS) it.asStreamIdentity() }
                .registerTagType(TagCourse::class.java, "course") { if (shape == STREAMS_KEYS_QUICK) it.asStreamIdentity() }
                .registerTagType(TagTerm::class.java, "term").registerTagType(TagLedger::class.java, "ledger")
                .registerTagType(TagRoom::class.java, "room").registerTagType(TagDay::class.java, "day")
            events.tagWith(SeatNoted::class.java) { TagCourse(it.courseCode) }
            if (keyed(shape)) events.streamIdentity(StreamIdentity.AS_STRING)
            if (shape.endsWith("-quick")) events.appendMode(EventAppendMode.QUICK)
            if (conjoined(shape)) events.tenancyStyle(TenancyStyle.CONJOINED)
            if (shape == BY_VALUE) events.dcbConflictScope(DcbConflictScope.TAG_VALUE)
            if (shape == RECORDING_TYPES) events.dcbConflictScope(DcbConflictScope.TAG_VALUE_RECORDING_EVENT_TYPES)
        }
    }
}
