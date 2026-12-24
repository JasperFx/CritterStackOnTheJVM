package net.jasperfx.interop

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import net.jasperfx.marten.ComputedIndex
import net.jasperfx.marten.GinIndexed
import net.jasperfx.marten.IndexedCreatedAt
import net.jasperfx.marten.IndexedLastModified
import net.jasperfx.marten.IndexedTenantId
import net.jasperfx.marten.MultiTenanted
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TenancyScope
import net.jasperfx.marten.UniqueIndex
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.SortOrder
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.UUID

// The documents of the index shapes (#42): the twins of interop/dotnet/MartenInterop/IndexFixtures.cs, with the same
// indexes declared on their mappings in [IndexShapes.configure] as `IndexShapes.Configure` declares there. One index
// for each kind of member the JVM can index, so the schema parity checks compare every definition both ways.
//
// The member names are the JVM's (`ownerId`), which give Marten's index names (`…_idx_owner_id`), and the stored
// names are .NET's (`OwnerId`, by @JsonProperty), which give Marten's expressions (`data ->> 'OwnerId'`).

private val NO_ID = UUID(0L, 0L)

/** The constants carry the .NET names, so the string-enum shape stores what .NET stores (#31). */
enum class InteropShade { Red, Green, Blue }

data class InteropPart(@JsonProperty("Name") val name: String, @JsonProperty("Weight") val weight: Int)

/** .NET's `InteropSeat` with its converter: a wrapper written as the bare number, and indexed as one. */
class InteropSeat @JsonCreator constructor(@get:JsonValue val value: Int) {
    override fun equals(other: Any?): Boolean = other is InteropSeat && other.value == value
    override fun hashCode(): Int = value
}

/** One member for each kind an index can be over. */
class InteropIndexed(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Name") var name: String = "",
    @JsonProperty("Email") var email: String = "",
    @JsonProperty("Small") var small: Short = 0,
    @JsonProperty("Number") var number: Int = 0,
    @JsonProperty("Big") var big: Long = 0,
    @JsonProperty("Ratio") var ratio: Float = 0f,
    @JsonProperty("Score") var score: Double = 0.0,
    @JsonProperty("Amount") var amount: BigDecimal = BigDecimal.ZERO,
    @JsonProperty("Active") var active: Boolean = false,
    @JsonProperty("OwnerId") var ownerId: UUID = NO_ID,
    @JsonProperty("Shade") var shade: InteropShade = InteropShade.Red,
    @JsonProperty("CreatedOn") var createdOn: LocalDateTime = LocalDateTime.of(1, 1, 1, 0, 0),
    @JsonProperty("SeenAt") var seenAt: OffsetDateTime = DOTNET_MIN_TIME,
    @JsonProperty("Day") var day: LocalDate = LocalDate.of(1, 1, 1),
    @JsonProperty("OpensAt") var opensAt: LocalTime = LocalTime.MIDNIGHT,
    @JsonProperty("Tags") var tags: List<String> = emptyList(),
    @JsonProperty("Ranks") var ranks: List<Int> = emptyList(),
    @JsonProperty("Parts") var parts: List<InteropPart> = emptyList(),
    @JsonProperty("Main") var main: InteropPart = InteropPart("", 0),
    @JsonProperty("Seat") var seat: InteropSeat = InteropSeat(0),
)

/** Conjoined tenancy, with indexes that are global, per tenant and on `tenant_id`. */
class InteropTenantIndexed(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Code") var code: String = "",
    @JsonProperty("Serial") var serial: String = "",
    @JsonProperty("Number") var number: Int = 0,
)

/** Conjoined tenancy with every computed index led by `tenant_id`. */
class InteropTenantFirstIndexed(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Code") var code: String = "",
    @JsonProperty("Serial") var serial: String = "",
    @JsonProperty("Number") var number: Int = 0,
)

/** A hierarchy with indexes on its table. */
open class InteropIndexedAnimal {
    @JsonProperty("Id") var id: UUID = NO_ID
    @JsonProperty("Name") var name: String = ""
    @JsonProperty("Legs") var legs: Int = 0
}

class InteropIndexedDog : InteropIndexedAnimal() {
    @JsonProperty("Breed") var breed: String = ""
}

/** Indexes declared by annotations alone. */
@GinIndexed
@IndexedLastModified
@IndexedCreatedAt
class InteropAnnotatedIndexed(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @UniqueIndex @JsonProperty("Number") var number: String = "",
    @UniqueIndex(indexName = "interop_annotated_route") @JsonProperty("Origin") var origin: String = "",
    @UniqueIndex(indexName = "interop_annotated_route") @JsonProperty("Destination") var destination: String = "",
)

/** Conjoined tenancy by annotation, with the tenant id index and a unique index within a tenant. */
@MultiTenanted
@IndexedTenantId
class InteropAnnotatedTenantIndexed(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @UniqueIndex(tenancyScope = TenancyScope.PER_TENANT) @JsonProperty("Code") var code: String = "",
)

/** A type whose primary key's default name is 65 characters: it ends in a hash of the whole name, as Marten's does. */
class InteropLongDocumentTypeNameForPrimaryKeyConstraint(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Name") var name: String = "")

/** The same under conjoined tenancy, where `tenant_id` joins the key and its name: 73 characters. */
class InteropLongDocumentTypeNameForPrimaryKeyTenanted(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Name") var name: String = "")

object IndexShapes {
    /** The index shapes' documents and their indexes, as `IndexShapes.Configure` in IndexFixtures.cs declares them. */
    fun configure(options: StoreOptions.Builder) {
        options.document(InteropIndexed::class.java) {
            it.index("name")
                .index("email") { i ->
                    i.casing = ComputedIndex.Casings.LOWER
                    i.isUnique = true
                    i.named("interop_indexed_email_lower")
                }
                .index("small")
                .index("number") { i ->
                    i.sortOrder = SortOrder.DESC
                    i.predicate = "(data ->> 'Number')::integer > 10"
                    i.named("interop_indexed_big_numbers")
                }
                .index("big")
                .index("ratio")
                .index("score")
                .index("amount")
                .index("active")
                .index("ownerId")
                .index("shade")
                .index("createdOn")
                .index("seenAt")
                .index("day")
                .index("opensAt")
                .index("tags")
                .index("ranks") { i -> i.method = IndexMethod.GIN }
                .index("parts") { i -> i.toGinWithJsonbPathOps() }
                .index("main.name")
                .index("main.weight")
                .index("seat")
                .index(listOf("ownerId", "active"))
                .index(listOf("name", "main.name")) { i -> i.casing = ComputedIndex.Casings.UPPER }
                .uniqueIndex("name", "number")
                .uniqueIndexNamed("interop_one_owner_day", "ownerId", "day")
                .ginIndexJsonData()
                .ginIndexJsonDataMember("parts")
                .ginIndexJsonDataMember("main.name")
                .indexLastModified()
                .indexCreatedAt()
        }
        options.document(InteropTenantIndexed::class.java) {
            it.multiTenanted()
                .index("number")
                .index("code") { i -> i.tenancyScope = TenancyScope.PER_TENANT }
                .uniqueIndex("serial")
                .uniqueIndexNamed("interop_code_per_tenant", TenancyScope.PER_TENANT, "code")
                .indexTenantId()
                .indexLastModified { i -> i.tenancyScope = TenancyScope.PER_TENANT }
        }
        options.document(InteropTenantFirstIndexed::class.java) {
            it.multiTenanted().startIndexesByTenantId()
                .index("number")
                .index("code") { i -> i.tenancyScope = TenancyScope.PER_TENANT }
                .uniqueIndex("serial")
                .uniqueIndexNamed("interop_first_code_per_tenant", TenancyScope.PER_TENANT, "code")
        }
        options.document(InteropIndexedAnimal::class.java) {
            it.addSubClass(InteropIndexedDog::class.java)
                .index("name")
                .uniqueIndex("legs", "name")
                .ginIndexJsonData()
                .indexLastModified()
        }
        options.registerDocumentType(InteropAnnotatedIndexed::class.java)
        options.registerDocumentType(InteropAnnotatedTenantIndexed::class.java)
        options.registerDocumentType(InteropLongDocumentTypeNameForPrimaryKeyConstraint::class.java)
        options.document(InteropLongDocumentTypeNameForPrimaryKeyTenanted::class.java) { it.multiTenanted() }
    }
}
