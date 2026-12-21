package marten.spike.support

import marten.spike.*
import java.util.UUID

object Fixtures {
    fun json(i: Int) = """{"name":"user-$i","tags":["a","b"],"n":$i}"""

    /** Q1's commit shape: upserts to two tables, a quick append with array parameters, a version-check select. */
    fun commitShape(uow: UnitOfWork, stream: UUID = UUID.randomUUID(), events: Int = 3, expected: Long? = null): QuickAppendEvents {
        uow.add(UpsertDocument("mt_doc_target", UUID.randomUUID(), json(1), UUID.randomUUID()))
        uow.add(UpsertDocument("mt_doc_user", UUID.randomUUID(), json(2), UUID.randomUUID()))
        val append = quickAppend(uow, stream, events, expected)
        uow.add(append)
        uow.add(AssertStreamVersion(stream, (expected ?: 0L) + events))
        return append
    }

    fun quickAppend(uow: UnitOfWork, stream: UUID, events: Int, expected: Long?): QuickAppendEvents {
        val r = uow.rentals
        val ids = r.rentUuids(events); val types = r.rentStrings(events); val bodies = r.rentStrings(events); val ts = r.rentLongs(events)
        for (i in 0 until events) {
            ids[i] = UUID.randomUUID(); types[i] = "member_joined"; bodies[i] = """{"member":"m$i","seq":$i}"""; ts[i] = 1_700_000_000_000L + i
        }
        return QuickAppendEvents(stream, ids, types, bodies, ts, expected)
    }
}
