package net.jasperfx.interop

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.DuplicateField
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TenancyScope
import net.jasperfx.marten.UniqueIndex
import net.jasperfx.marten.UniqueIndexType
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.SortOrder
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID

// The documents of the duplicated-field shapes (#42): the twins of interop/dotnet/MartenInterop/DuplicatedFixtures.cs,
// with the same duplicated fields declared on their mappings in [DuplicatedShapes.configure] as
// `DuplicatedShapes.Configure` declares there. One duplicated field for each kind of member a column can hold, so the
// schema parity checks compare every column and index both ways, and `DuplicatedFieldInteropTests` compares what
// each runtime's writes leave in the columns.
//
// The stored names are .NET's (`OwnerId`, by @JsonProperty), which give Marten's column names (`owner_id`) and
// Marten's fill expressions (`data ->> 'OwnerId'`).

private val NO_ID = UUID(0L, 0L)

/** One duplicated field for each kind of member a column can hold. */
class InteropDuplicated(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Name") var name: String? = null,
    @JsonProperty("Active") var active: Boolean = false,
    @JsonProperty("Small") var small: Short = 0,
    @JsonProperty("Number") var number: Int = 0,
    @JsonProperty("Big") var big: Long = 0,
    @JsonProperty("Ratio") var ratio: Float = 0f,
    @JsonProperty("Score") var score: Double = 0.0,
    @JsonProperty("Amount") var amount: BigDecimal = BigDecimal.ZERO,
    @JsonProperty("OwnerId") var ownerId: UUID = NO_ID,
    @JsonProperty("Shade") var shade: InteropShade = InteropShade.Red,
    @JsonProperty("MaybeShade") var maybeShade: InteropShade? = null,
    /** .NET's `DateTime` with no offset. */
    @JsonProperty("CreatedOn") var createdOn: LocalDateTime? = null,
    /** .NET's `DateTime` in UTC. */
    @JsonProperty("HappenedAt") var happenedAt: Instant? = null,
    @JsonProperty("SeenAt") var seenAt: OffsetDateTime? = null,
    @JsonProperty("Day") var day: LocalDate = LocalDate.of(1, 1, 1),
    @JsonProperty("OpensAt") var opensAt: LocalTime = LocalTime.MIDNIGHT,
    @JsonProperty("Elapsed") var elapsed: Duration = Duration.ZERO,
    @JsonProperty("Tags") var tags: Array<String>? = null,
    @JsonProperty("Ranks") var ranks: IntArray? = null,
    @JsonProperty("Owners") var owners: Array<UUID>? = null,
    @JsonProperty("Labels") var labels: List<String>? = null,
    @JsonProperty("Main") var main: InteropPart? = null,
    @JsonProperty("Seat") var seat: InteropSeat = InteropSeat(0),
    @JsonProperty("MaybeNumber") var maybeNumber: Int? = null,
    /** Not duplicated: the second member of a computed index whose first member is. */
    @JsonProperty("Note") var note: String? = null,
)

/** A list duplicated with the column type Marten picks for it, `jsonb`. */
class InteropDuplicatedList(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Numbers") var numbers: List<Int>? = null)

/** A char, which Marten gives a `text` column. */
class InteropDuplicatedLetter(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Letter") var letter: Char = '\u0000')

/** Conjoined tenancy, with a duplicated field and a unique index over one within a tenant. */
class InteropDuplicatedTenant(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Code") var code: String = "",
    @JsonProperty("Number") var number: Int = 0,
)

/** A hierarchy: two duplicated members of the root and two of a sub-class, one of them nested. */
open class InteropDuplicatedAnimal {
    @JsonProperty("Id") var id: UUID = NO_ID
    @JsonProperty("Name") var name: String = ""
    @JsonProperty("Coat") var coat: InteropShade = InteropShade.Red
}

class InteropDuplicatedDog : InteropDuplicatedAnimal() {
    @JsonProperty("Breed") var breed: String? = null
    @JsonProperty("Collar") var collar: InteropPart? = null
}

/** Duplicated fields declared by annotations alone. */
class InteropDuplicatedAnnotated(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @DuplicateField @JsonProperty("Name") var name: String? = null,
    @DuplicateField(pgType = "text", notNull = true, indexMethod = IndexMethod.HASH, indexName = "interop_duplicated_annotated_code")
    @JsonProperty("Code") var code: String = "",
    @DuplicateField(indexSortOrder = SortOrder.DESC) @JsonProperty("Rank") var rank: Int = 0,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD) @JsonProperty("Serial") var serial: String? = null,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, indexName = "interop_duplicated_annotated_route") @JsonProperty("Origin") var origin: String? = null,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, indexName = "interop_duplicated_annotated_route")
    @JsonProperty("Destination") var destination: String? = null,
)

object DuplicatedShapes {
    /**
     * The duplicated-field shapes' documents and their fields, as `DuplicatedShapes.Configure` in DuplicatedFixtures.cs
     * declares them. [ownerNotNull] false leaves `owner_id` nullable, for the one test that adds the columns to a
     * table with rows: a NOT NULL column cannot be added to one, in Marten or here. [localTimes] false leaves out
     * the field on `createdOn`, a `LocalDateTime`: under the shape whose `DateTime` columns are
     * `timestamp with time zone` the store refuses it when it is built, and Marten refuses the write.
     */
    fun configure(options: StoreOptions.Builder, ownerNotNull: Boolean = true, localTimes: Boolean = true) {
        options.document(InteropDuplicated::class.java) {
            it.duplicate("name")
                .duplicate("active")
                .duplicate("small")
                .duplicate("number") { f ->
                    f.index { i ->
                        i.sortOrder = SortOrder.DESC
                        i.named("interop_duplicated_numbers")
                    }
                }
                .duplicate("big")
                .duplicate("ratio")
                .duplicate("score")
                .duplicate("amount")
                .duplicate("ownerId") { f -> f.notNull(ownerNotNull) }
                .duplicate("shade")
                .duplicate("maybeShade")
            if (localTimes) it.duplicate("createdOn")
            it.duplicate("happenedAt")
                .duplicate("seenAt")
                .duplicate("day")
                .duplicate("opensAt")
                .duplicate("elapsed")
                .duplicate("tags")
                .duplicate("ranks") { f -> f.index { i -> i.method = IndexMethod.GIN } }
                .duplicate("owners")
                .duplicate("labels") { f -> f.pgType("text[]") }
                .duplicate("main.name")
                .duplicate("main.weight")
                .duplicate("seat")
                .duplicate("maybeNumber")
                // a computed index over a duplicated member and one that is not
                .index(listOf("name", "note"))
        }
        options.document(InteropDuplicatedList::class.java) { it.duplicate("numbers") }
        options.document(InteropDuplicatedLetter::class.java) { it.duplicate("letter") }
        options.document(InteropDuplicatedTenant::class.java) {
            it.multiTenanted()
                .duplicate("code")
                .uniqueIndexNamed("interop_duplicated_number_per_tenant", UniqueIndexType.DUPLICATED_FIELD, TenancyScope.PER_TENANT, "number")
        }
        options.document(InteropDuplicatedAnimal::class.java) {
            it.addSubClass(InteropDuplicatedDog::class.java)
                .duplicate("name")
                .duplicate("coat")
                .duplicate(InteropDuplicatedDog::class.java, "breed")
                .duplicate(InteropDuplicatedDog::class.java, "collar.name")
        }
        options.registerDocumentType(InteropDuplicatedAnnotated::class.java)
    }
}
