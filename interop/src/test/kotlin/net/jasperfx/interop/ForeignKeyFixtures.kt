package net.jasperfx.interop

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.ForeignKey
import net.jasperfx.marten.StoreOptions
import net.jasperfx.weasel.schema.CascadeAction
import net.jasperfx.weasel.tables.IndexMethod
import java.util.UUID

// The documents of the foreign key shape (#42): the twins of interop/dotnet/MartenInterop/ForeignKeyFixtures.cs, with
// the same keys declared on their mappings in [ForeignKeyShapes.configure] as `ForeignKeyShapes.Configure` declares
// there, so the schema parity checks compare every constraint, every column a key adds and every index on one, both
// ways, and `ForeignKeyInteropTests` compares which writes each runtime's keys refuse.
//
// The stored names are .NET's (`AuthorId`, by @JsonProperty), which give Marten's column names (`author_id`).

private val NO_ID = UUID(0L, 0L)

/** The referenced document of most keys. */
class InteropFkAuthor(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Name") var name: String = "")

/** Referenced by its string id: the referencing column is a varchar. */
class InteropFkSeries(@JsonProperty("Id") var id: String = "")

class InteropFkPublisher(@JsonProperty("Id") var id: UUID = NO_ID)

class InteropFkOrigin(@JsonProperty("PublisherId") var publisherId: UUID? = null)

/**
 * One key of each kind a single-tenanted type can have: plain, with cascade actions, a name of its own and a hash
 * index, on a nested member, to a string id, and to a table the store does not own.
 */
class InteropFkBook(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("Title") var title: String = "",
    @JsonProperty("AuthorId") var authorId: UUID? = null,
    @JsonProperty("EditorId") var editorId: UUID? = null,
    @JsonProperty("SeriesId") var seriesId: String? = null,
    @JsonProperty("CustomerCode") var customerCode: Int? = null,
    @JsonProperty("Origin") var origin: InteropFkOrigin = InteropFkOrigin(),
)

/** Keyed by the id of the author it belongs to: the id is the key, and it cascades. */
class InteropFkProfile(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("Bio") var bio: String = "")

/** A key to its own table. */
class InteropFkCategory(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("ParentId") var parentId: UUID? = null)

/** A key by annotation alone. */
class InteropFkAnnotated(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @field:ForeignKey(InteropFkAuthor::class) @JsonProperty("AuthorId") var authorId: UUID? = null,
)

class InteropFkTenantParent(@JsonProperty("Id") var id: UUID = NO_ID)

/** Conjoined, referencing a conjoined type: the tenant is in the key. The second key has a name of its own. */
class InteropFkTenantChild(
    @JsonProperty("Id") var id: UUID = NO_ID,
    @JsonProperty("ParentId") var parentId: UUID? = null,
    @JsonProperty("OtherParentId") var otherParentId: UUID? = null,
)

/** Conjoined, referencing a type that is not: the key is the column alone. */
class InteropFkTenantNote(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("AuthorId") var authorId: UUID? = null)

/** Conjoined, with its key to a conjoined type declared BEFORE `multiTenanted()`. */
class InteropFkLateTenantChild(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("ParentId") var parentId: UUID? = null)

/** Two conjoined types whose key's generated name is over 63 characters, and ends in a hash. */
class InteropFkLongTenantChildDocument(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("LongParentId") var longParentId: UUID? = null)

/** A hierarchy that is referenced by its root, and whose root holds a key of its own. */
open class InteropFkAnimal(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("OwnerId") var ownerId: UUID? = null)

class InteropFkDog(id: UUID = NO_ID, ownerId: UUID? = null, @JsonProperty("Name") var name: String = "") : InteropFkAnimal(id, ownerId)

class InteropFkLeash(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("AnimalId") var animalId: UUID? = null)

/** The documents of the key declarations measured against Marten: a member declared a key twice, a key on the id, a lone type. */
class InteropFkProbeTwice(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("AuthorId") var authorId: UUID? = null)

class InteropFkProbeOutside(@JsonProperty("Id") var id: UUID = NO_ID)

class InteropFkProbeLone(@JsonProperty("Id") var id: UUID = NO_ID, @JsonProperty("ParentId") var parentId: UUID? = null)

object ForeignKeyShapes {
    /** The schema and the table of the key to a table no store owns: [ensureExternalTable] creates it. */
    const val EXTERNAL_SCHEMA = "interop_external"
    const val EXTERNAL_TABLE = "customers"

    /** As `ForeignKeyShapes.Configure` in ForeignKeyFixtures.cs, declaration for declaration and in its order. */
    fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(InteropFkAuthor::class.java)
        options.document(InteropFkBook::class.java) {
            it.foreignKey("authorId", InteropFkAuthor::class.java)
                .foreignKey("editorId", InteropFkAuthor::class.java, { fk ->
                    fk.onDelete = CascadeAction.CASCADE
                    fk.onUpdate = CascadeAction.SET_NULL
                    fk.named("interop_book_editor")
                }, { index -> index.method = IndexMethod.HASH })
                .foreignKey("seriesId", InteropFkSeries::class.java)
                .foreignKey("origin.publisherId", InteropFkPublisher::class.java)
                .foreignKey("customerCode", EXTERNAL_SCHEMA, EXTERNAL_TABLE, "code") { fk -> fk.onDelete = CascadeAction.SET_NULL }
        }
        options.document(InteropFkProfile::class.java) { it.foreignKey("id", InteropFkAuthor::class.java) { fk -> fk.onDelete = CascadeAction.CASCADE } }
        options.document(InteropFkCategory::class.java) { it.foreignKey("parentId", InteropFkCategory::class.java) }
        options.registerDocumentType(InteropFkAnnotated::class.java)

        options.document(InteropFkTenantParent::class.java) { it.multiTenanted() }
        options.document(InteropFkTenantChild::class.java) {
            it.multiTenanted()
                .foreignKey("parentId", InteropFkTenantParent::class.java)
                .foreignKey("otherParentId", InteropFkTenantParent::class.java) { fk -> fk.named("interop_tenant_child_other") }
        }
        options.document(InteropFkTenantNote::class.java) { it.multiTenanted().foreignKey("authorId", InteropFkAuthor::class.java) }
        options.document(InteropFkLateTenantChild::class.java) { it.foreignKey("parentId", InteropFkTenantParent::class.java).multiTenanted() }
        options.document(InteropFkLongTenantChildDocument::class.java) { it.multiTenanted().foreignKey("longParentId", InteropFkTenantParent::class.java) }

        options.document(InteropFkAnimal::class.java) { it.addSubClass(InteropFkDog::class.java).foreignKey("ownerId", InteropFkAuthor::class.java) }
        options.document(InteropFkLeash::class.java) { it.foreignKey("animalId", InteropFkAnimal::class.java) }
    }

    /** As `ForeignKeyShapes.ConfigureKeyDeclaredTwice`: one member made a key twice, the same way. */
    fun configureKeyDeclaredTwice(options: StoreOptions.Builder) {
        options.registerDocumentType(InteropFkAuthor::class.java)
        options.document(InteropFkProbeTwice::class.java) {
            it.foreignKey("authorId", InteropFkAuthor::class.java).foreignKey("authorId", InteropFkAuthor::class.java)
        }
    }

    /** As `ForeignKeyShapes.ConfigureKeyDeclaredTwiceDifferently`: the second time with a cascading delete. */
    fun configureKeyDeclaredTwiceDifferently(options: StoreOptions.Builder) {
        options.registerDocumentType(InteropFkAuthor::class.java)
        options.document(InteropFkProbeTwice::class.java) {
            it.foreignKey("authorId", InteropFkAuthor::class.java).foreignKey("authorId", InteropFkAuthor::class.java) { fk -> fk.onDelete = CascadeAction.CASCADE }
        }
    }

    /** As `ForeignKeyShapes.ConfigureKeyNotYetDeclared`: the same two documents with no key. */
    fun configureKeyNotYetDeclared(options: StoreOptions.Builder) {
        options.registerDocumentType(InteropFkAuthor::class.java)
        options.registerDocumentType(InteropFkProbeTwice::class.java)
    }

    /** As `ForeignKeyShapes.ConfigureKeyByAttributeAndRegistry`: the annotation's key declared again on the mapping. */
    fun configureKeyByAttributeAndRegistry(options: StoreOptions.Builder) {
        options.registerDocumentType(InteropFkAuthor::class.java)
        options.document(InteropFkAnnotated::class.java) { it.foreignKey("authorId", InteropFkAuthor::class.java) }
    }

    /** As `ForeignKeyShapes.ConfigureOutsideKeyOnTheId`: a key to a table no store owns, on the id member. */
    fun configureOutsideKeyOnTheId(options: StoreOptions.Builder) {
        options.document(InteropFkProbeOutside::class.java) { it.foreignKey("id", EXTERNAL_SCHEMA, "accounts", "id") }
    }

    /** As `ForeignKeyShapes.ConfigureSingleTenantedToConjoined`: a single-tenanted type with a key to a conjoined one. */
    fun configureSingleTenantedToConjoined(options: StoreOptions.Builder) {
        options.document(InteropFkTenantParent::class.java) { it.multiTenanted() }
        options.document(InteropFkProbeLone::class.java) { it.foreignKey("parentId", InteropFkTenantParent::class.java) }
    }

    /**
     * The table of the key to a table no store owns, `interop_external.customers(code)`, created once and kept: the
     * harness drops and creates the shapes' own schemas, never this one.
     */
    fun ensureExternalTable(connection: java.sql.Connection) {
        connection.createStatement().use { s ->
            s.execute("create schema if not exists interop_external")
            s.execute("create table if not exists interop_external.customers (code integer primary key)")
            s.execute("insert into interop_external.customers (code) values (1), (2) on conflict do nothing")
            // the table of the probe of a key to another table on the id member
            s.execute("create table if not exists interop_external.accounts (id uuid primary key)")
            s.execute("insert into interop_external.accounts (id) values ('00000000-0000-0000-0000-0000000000a1') on conflict do nothing")
        }
    }
}
