package net.jasperfx.critterstack.spring.testing

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import java.util.UUID

/** Work inside the transaction, just before a save is sent, with the stream the save appends to: where an outbox writes. */
class BeforeSave(private val work: (UUID) -> Unit) : DocumentSessionListener {
    override fun beforeSaveChanges(session: DocumentSession) = work(session.pendingChanges.streams().single().id())
}
