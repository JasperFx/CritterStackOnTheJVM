package net.jasperfx.marten.testing

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.sessions.SessionImpl

/**
 * The session's internal `store` for tests outside the marten module (#34): the first step of document storage has
 * the upsert as an internal operation, and the public `store` call arrives with the next document issue. Delete this
 * when it does.
 */
object DocumentTesting {
    /**
     * Queue the upsert of [document] in [session]'s unit of work. [revision] is for a type stored with numeric
     * revisions: 0 writes the next one, anything else is written as given and only over a lower stored one.
     */
    @JvmStatic @JvmOverloads
    fun store(session: DocumentSession, document: Any, revision: Long = 0L) {
        (session as SessionImpl).storeDocument(document, revision)
    }
}
