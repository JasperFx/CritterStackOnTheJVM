package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.DocumentTypeMetadata
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.Version
import net.jasperfx.marten.delete
import net.jasperfx.marten.load
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

private val NIL = UUID(0L, 0L)

/** The root of a hierarchy, with the stored document type read into a member. */
internal open class Animal(var id: UUID = NIL, var name: String = "", @DocumentTypeMetadata var kind: String? = null)
internal class Dog(id: UUID = NIL, name: String = "", var tricks: Int = 0) : Animal(id, name)
internal class Cat(id: UUID = NIL, name: String = "", var lives: Int = 9) : Animal(id, name)
internal class BigDog(id: UUID = NIL, name: String = "") : Animal(id, name)

/** A sub-class nobody registered. */
internal class Ferret(id: UUID = NIL, name: String = "") : Animal(id, name)

internal class Kennel {
    internal class Puppy(id: UUID = NIL, name: String = "") : Animal(id, name)
}

/** A sealed hierarchy: its sub-classes are known without scanning. */
internal sealed class Shape(var id: UUID = NIL)
internal class Circle(id: UUID = NIL, var radius: Int = 0) : Shape(id)
internal sealed class Polygon(id: UUID = NIL) : Shape(id)
internal class Square(id: UUID = NIL, var side: Int = 0) : Polygon(id)

/** An abstract type is a hierarchy even before a sub-class is named, as in Marten. */
internal abstract class Vessel(var id: UUID = NIL)

/** A hierarchy guarded by its Guid version, under conjoined tenancy. */
internal open class Asset(var id: UUID = NIL, var label: String = "", @Version var version: UUID = NIL)
internal class Laptop(id: UUID = NIL, label: String = "", var ram: Int = 0) : Asset(id, label)

internal class NotAnAnimal(var id: UUID = NIL)

/**
 * Document hierarchies (#37), the JVM's own tests beside `DocumentHierarchyCompliance`: the mapping and its aliases,
 * the `mt_doc_type` column, the class a row is read back as, the one identity map and version a hierarchy shares, and
 * what is refused.
 */
class DocumentHierarchyTests : StoreContext<DocumentHierarchyFixture>(DocumentHierarchyFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun <T : Any> mapping(type: Class<T>, configure: (DocumentMapping.Builder<T>) -> Unit): DocumentMapping<T> {
        val options = StoreOptions.builder(NoDatabase).document(type) { configure(it) }.build()
        @Suppress("UNCHECKED_CAST")
        return options.documentMappings.single() as DocumentMapping<T>
    }

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    private fun cell(table: String, column: String, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append("::text from ")
            .appendIdentifier(DbObjectName(fixture.schemaName, table)).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun rows(table: String): Int = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select count(*) from ").appendIdentifier(DbObjectName(fixture.schemaName, table)).toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    // ---------------------------------------------------------------- the mapping (no database)

    @Test
    fun a_hierarchy_is_one_mapping_with_a_document_type_column() {
        val animal = mapping(Animal::class.java) { it.addSubClass(Dog::class.java).addSubClass(Cat::class.java) }

        assertTrue(animal.isHierarchy)
        assertEquals(listOf(Dog::class.java to "dog", Cat::class.java to "cat"), animal.subClasses.map { it.documentType to it.alias })
        val table = DocumentTables.columnsOf(animal)
        assertEquals(listOf("id", "data", "mt_last_modified", "mt_version", "mt_dotnet_type", "mt_doc_type"), table.columns.map { it.name })
        assertEquals(listOf("mt_doc_animal_idx_mt_doc_type"), table.indexes.map { it.name.value })
        assertEquals("BASE", animal.aliasFor(Animal::class.java))
        assertEquals("dog", animal.aliasFor(Dog::class.java))
        assertSame(Cat::class.java, animal.typeFor("CAT"), "Marten's TypeFor ignores case")
        assertSame(Animal::class.java, animal.typeFor("BASE"))
        assertEquals("kind", animal.metadataMember(MetadataColumn.DOCUMENT_TYPE))

        assertFalse(mapping(Parcel::class.java) {}.isHierarchy)
    }

    @Test
    fun the_default_alias_of_a_sub_class_is_martens() {
        assertEquals("dog", DocumentMapping.defaultSubClassAlias(Dog::class.java))
        assertEquals("big_dog", DocumentMapping.defaultSubClassAlias(BigDog::class.java), "camel case is split")
        // Marten's GetTypeMartenAlias for a nested type: Declaring.Name, the dot to an underscore, then the camel-case split
        assertEquals("kennel___puppy", DocumentMapping.defaultSubClassAlias(Kennel.Puppy::class.java))

        val aliased = mapping(Animal::class.java) { it.addSubClass(Dog::class.java, "Hound") }
        assertEquals("hound", aliased.aliasFor(Dog::class.java))
    }

    @Test
    fun a_sealed_type_brings_every_class_it_permits() {
        val shape = mapping(Shape::class.java) { it.addSubClassHierarchy() }

        assertEquals(setOf(Circle::class.java, Polygon::class.java, Square::class.java), shape.subClasses.map { it.documentType }.toSet())

        val named = mapping(Animal::class.java) { it.addSubClassHierarchy(Dog::class.java, Cat::class.java) }
        assertEquals(listOf("dog", "cat"), named.subClasses.map { it.alias })

        val open = assertThrows(InvalidDocumentException::class.java) { mapping(Animal::class.java) { it.addSubClassHierarchy() } }
        assertTrue(open.message!!.contains("is not sealed"), open.message)
    }

    @Test
    fun an_abstract_type_is_a_hierarchy_without_a_sub_class() {
        assertTrue(mapping(Vessel::class.java) {}.isHierarchy)
    }

    @Test
    fun what_cannot_be_a_sub_class_is_refused() {
        @Suppress("UNCHECKED_CAST")
        val stranger = assertThrows(InvalidDocumentException::class.java) {
            mapping(Animal::class.java) { it.addSubClass(NotAnAnimal::class.java as Class<out Animal>) }
        }
        assertTrue(stranger.message!!.contains("is not a sub-class of"), stranger.message)

        val clash = assertThrows(InvalidDocumentException::class.java) {
            mapping(Animal::class.java) { it.addSubClass(Dog::class.java, "pet").addSubClass(Cat::class.java, "pet") }
        }
        assertTrue(clash.message!!.contains("would both be stored under the alias 'pet'"), clash.message)

        val base = assertThrows(InvalidDocumentException::class.java) { mapping(Animal::class.java) { it.addSubClass(Dog::class.java, "base") } }
        assertTrue(base.message!!.contains("the alias of the hierarchy's own type"), base.message)

        val twice = assertThrows(InvalidDocumentException::class.java) {
            StoreOptions.builder(NoDatabase)
                .document(Animal::class.java) { it.addSubClass(Dog::class.java) }
                .registerDocumentType(Dog::class.java)
                .build()
        }
        assertTrue(twice.message!!.contains(Dog::class.java.name), twice.message)
    }

    // ---------------------------------------------------------------- the columns

    @Test
    fun a_row_says_which_class_it_is() {
        val animal = Animal(id = UUID.randomUUID(), name = "generic")
        val dog = Dog(id = UUID.randomUUID(), name = "Rex", tricks = 3)
        saved(animal, dog)

        assertEquals("BASE", cell("mt_doc_animal", "mt_doc_type", animal.id))
        assertEquals("dog", cell("mt_doc_animal", "mt_doc_type", dog.id))
        assertEquals(Dog::class.java.name, cell("mt_doc_animal", "mt_dotnet_type", dog.id), "the class that was stored")
        assertEquals(2, rows("mt_doc_animal"))
        val metadata = store.querySession().use { it.metadataFor(dog) }!!
        assertEquals("dog", metadata.documentType)
        assertEquals(Dog::class.java.name, metadata.dotNetType)
    }

    @Test
    fun the_document_type_is_read_into_its_member() {
        val dog = Dog(id = UUID.randomUUID(), name = "Rex")
        val animal = Animal(id = UUID.randomUUID(), name = "generic")
        saved(dog, animal)

        store.querySession().use { query ->
            assertEquals("dog", query.load<Animal>(dog.id)!!.kind)
            assertEquals("BASE", query.load<Animal>(animal.id)!!.kind)
        }
    }

    // ---------------------------------------------------------------- reading

    @Test
    fun load_many_through_a_sub_class_leaves_the_other_classes_out() {
        val rex = Dog(id = UUID.randomUUID(), name = "Rex", tricks = 3)
        val tom = Cat(id = UUID.randomUUID(), name = "Tom")
        val generic = Animal(id = UUID.randomUUID(), name = "generic")
        saved(rex, tom, generic)
        val ids = listOf(rex.id, tom.id, generic.id)

        store.querySession().use { query ->
            assertEquals(listOf("Rex"), query.loadMany<Dog>(ids).map { it.name })
            assertEquals(setOf("Rex", "Tom", "generic"), query.loadMany<Animal>(ids).map { it.name }.toSet())
            assertEquals(3, query.loadMany<Dog>(ids).single().tricks)
        }
    }

    @Test
    fun a_batch_reads_a_sub_class_and_a_sibling_id_gives_null() {
        val rex = Dog(id = UUID.randomUUID(), name = "Rex")
        val tom = Cat(id = UUID.randomUUID(), name = "Tom")
        saved(rex, tom)

        store.querySession().use { query ->
            val batch = query.createBatchQuery()
            val asRoot = batch.load(Animal::class.java, rex.id)
            val asDog = batch.load(Dog::class.java, rex.id)
            val asCat = batch.load(Cat::class.java, rex.id)
            batch.execute()

            assertSame(Dog::class.java, asRoot.get()!!.javaClass)
            assertEquals("Rex", asDog.get()!!.name)
            assertNull(asCat.get())
        }
    }

    @Test
    fun an_identity_session_keeps_one_document_per_id_for_the_whole_hierarchy() {
        val rex = Dog(id = UUID.randomUUID(), name = "Rex")
        saved(rex)

        store.identitySession().use { session ->
            val asRoot = session.load<Animal>(rex.id)!!
            val before = session.requestCount

            assertSame(asRoot, session.load<Dog>(rex.id), "the same row, the same document")
            assertNull(session.load<Cat>(rex.id), "the id is a dog's")
            assertEquals(listOf(asRoot), session.loadMany<Animal>(listOf(rex.id)))
            assertTrue(session.loadMany<Cat>(listOf(rex.id)).isEmpty())
            assertEquals(before, session.requestCount, "all of it answered from the identity map")
        }
    }

    // ---------------------------------------------------------------- writing

    @Test
    fun insert_update_and_delete_work_through_a_sub_class() {
        val rex = Dog(id = UUID.randomUUID(), name = "Rex", tricks = 1)
        store.lightweightSession().use { it.insert(rex); it.saveChanges() }

        rex.tricks = 2
        store.lightweightSession().use { it.update(rex); it.saveChanges() }
        assertEquals(2, store.querySession().use { it.load<Dog>(rex.id) }!!.tricks)
        assertEquals("dog", cell("mt_doc_animal", "mt_doc_type", rex.id))

        // Marten deletes by id through the hierarchy's own storage: the row goes whatever class named it
        store.lightweightSession().use { it.delete<Cat>(rex.id); it.saveChanges() }
        assertNull(store.querySession().use { it.load<Animal>(rex.id) })
    }

    @Test
    fun storing_an_id_as_another_class_changes_the_rows_class() {
        val id = UUID.randomUUID()
        saved(Dog(id = id, name = "Rex"))

        saved(Cat(id = id, name = "Tom"))

        assertEquals(1, rows("mt_doc_animal"))
        assertEquals("cat", cell("mt_doc_animal", "mt_doc_type", id))
        assertSame(Cat::class.java, store.querySession().use { it.load<Animal>(id) }!!.javaClass)
    }

    @Test
    fun a_hierarchy_shares_one_version_per_id() {
        val laptop = Laptop(id = UUID.randomUUID(), label = "first", ram = 16)
        saved(laptop, tenant = "red")
        val stored = laptop.version
        assertFalse(stored == NIL)

        store.lightweightSession("red").use { session ->
            val loaded = session.load<Asset>(laptop.id)!!
            assertSame(Laptop::class.java, loaded.javaClass)
            assertEquals(stored, session.versionFor(loaded))
            (loaded as Laptop).ram = 32
            session.store(loaded)
            session.saveChanges()
            assertFalse(loaded.version == stored)
        }

        val stale = Laptop(id = laptop.id, label = "stale", ram = 8).also { it.version = stored }
        val refused = assertThrows(ConcurrencyException::class.java) {
            store.lightweightSession("red").use { it.store(stale); it.saveChanges() }
        }
        assertNotNull(refused.message)
        assertNull(store.querySession("blue").use { it.load<Laptop>(laptop.id) }, "another tenant's")
    }

    // ---------------------------------------------------------------- refused, and cleaning

    @Test
    fun a_sub_class_nobody_registered_is_refused_and_not_given_a_table_of_its_own() {
        val refused = assertThrows(InvalidDocumentException::class.java) {
            store.lightweightSession().use { it.store(Ferret(id = UUID.randomUUID(), name = "Slinky")); it.saveChanges() }
        }

        assertTrue(refused.message!!.contains("Unknown subclass type"), refused.message)
        assertTrue(refused.message!!.contains("addSubClass"), refused.message)
    }

    @Test
    fun a_sub_class_has_no_mapping_of_its_own() {
        val refused = assertThrows(IllegalArgumentException::class.java) { store.mappingFor(Dog::class.java) }

        assertTrue(refused.message!!.contains(Animal::class.java.name), refused.message)
        assertTrue(store.mappingFor(Animal::class.java).isHierarchy)
    }

    @Test
    fun deleting_the_documents_of_a_sub_class_leaves_the_rest_of_the_table() {
        saved(Dog(id = UUID.randomUUID(), name = "Rex"), Dog(id = UUID.randomUUID(), name = "Fido"), Cat(id = UUID.randomUUID(), name = "Tom"),
            Animal(id = UUID.randomUUID(), name = "generic"))

        store.advanced.clean.deleteDocumentsByType(Dog::class.java)
        assertEquals(2, rows("mt_doc_animal"))

        store.advanced.clean.deleteDocumentsByType(Animal::class.java)
        assertEquals(0, rows("mt_doc_animal"))
    }

    @Test
    fun a_sealed_hierarchy_round_trips_every_class() {
        val circle = Circle(id = UUID.randomUUID(), radius = 2)
        val square = Square(id = UUID.randomUUID(), side = 3)
        saved(circle, square)

        store.querySession().use { query ->
            assertEquals(2, (query.load<Shape>(circle.id) as Circle).radius)
            assertEquals(3, query.load<Polygon>(square.id).let { it as Square }.side)
            assertNull(query.load<Circle>(square.id))
            assertEquals("square", query.metadataFor(square)!!.documentType)
        }
    }
}

class DocumentHierarchyFixture : StoreFixture("documents_hierarchy") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(Animal::class.java) { it.addSubClass(Dog::class.java).addSubClass(Cat::class.java) }
            .document(Shape::class.java) { it.addSubClassHierarchy() }
            .document(Asset::class.java) { it.multiTenanted().addSubClass(Laptop::class.java) }
            .registerDocumentType(Parcel::class.java)
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
