package net.jasperfx.interop

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import java.util.UUID

// The twins of RefusedSaveFixtures.cs (#54): the tagged events of TagFixtures.kt, and two document types with a unique
// index and a foreign key to refuse one.

class RefusedOwner(var id: UUID = UUID(0L, 0L))

class RefusedNote(var id: UUID = UUID(0L, 0L), var title: String = "", var ownerId: UUID? = null)

/** The JVM store's settings for the shapes `refused-saves…`, as `RefusedSaveShapes` in the console. */
object RefusedSaveShapes {
    const val GUIDS = "refused-saves"
    const val KEYS_QUICK = "refused-saves-string-quick"

    val names: List<String> = listOf(GUIDS, KEYS_QUICK)

    fun configure(shape: String, options: StoreOptions.Builder) {
        TagShapes.configure(TagShapes.GUIDS, options)
        options.document(RefusedOwner::class.java) { }
        options.document(RefusedNote::class.java) { it.uniqueIndex("title").foreignKey("ownerId", RefusedOwner::class.java) }
        if (shape == KEYS_QUICK) options.events { it.streamIdentity(StreamIdentity.AS_STRING).appendMode(EventAppendMode.QUICK) }
    }
}
