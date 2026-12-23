package net.jasperfx.marten.testing

import net.jasperfx.weasel.testing.*
import net.jasperfx.weasel.*

import net.jasperfx.marten.*
import java.util.UUID

object Fixtures {
    fun json(i: Int) = """{"name":"user-$i","tags":["a","b"],"n":$i}"""

    /** Q1's commit shape: upserts to two tables, a quick append with array parameters, a version-check select. */
    fun commitShape(uow: UnitOfWork, stream: UUID = UUID.randomUUID(), events: Int = 3, expected: Long? = null): QuickAppendEvents {
        uow.add(UpsertDocument(SpikeStore.TARGET, UUID.randomUUID(), json(1), UUID.randomUUID()))
        uow.add(UpsertDocument(SpikeStore.USER, UUID.randomUUID(), json(2), UUID.randomUUID()))
        val append = quickAppend(uow, stream, events, expected)
        uow.add(append)
        uow.add(AssertStreamVersion(SpikeStore.options, stream, (expected ?: 0L) + events))
        return append
    }

    fun quickAppend(uow: UnitOfWork, stream: UUID, events: Int, expected: Long?): QuickAppendEvents {
        val r = uow.rentals
        val ids = r.rentUuids(events); val types = r.rentStrings(events); val bodies = r.rentStrings(events); val ts = r.rentLongs(events)
        for (i in 0 until events) {
            ids[i] = UUID.randomUUID(); types[i] = "member_joined"; bodies[i] = """{"member":"m$i","seq":$i}"""; ts[i] = 1_700_000_000_000L + i
        }
        return QuickAppendEvents(SpikeStore.options, stream, ids, types, bodies, ts, expected)
    }

    /** A unit of work whose `position` statement fails with `kind`; returns it, that index, and its SQL (Q2). */
    fun failingUow(position: String, kind: String): Triple<UnitOfWork, Int, String> {
        val existing = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().add(InsertUser(SpikeStore.USER, existing, "{}", UUID.randomUUID(), null, null)))
        val stream = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().also { it.add(Fixtures.quickAppend(it, stream, 1, null)) })
        val uow = UnitOfWork()
        val failing: StorageOperation = when (kind) {
            "unique violation" -> InsertUser(SpikeStore.USER, existing, "{}", UUID.randomUUID(), null, null)
            "check violation" -> InsertUser(SpikeStore.USER, UUID.randomUUID(), "{}", UUID.randomUUID(), null, -1)
            "function raising (MT003)" -> Fixtures.quickAppend(uow, stream, 2, expected = 99)
            else -> error(kind)
        }
        val fillers = listOf<StorageOperation>(
            UpsertDocument(SpikeStore.TARGET, UUID.randomUUID(), "{}", UUID.randomUUID()),
            InsertUser(SpikeStore.USER, UUID.randomUUID(), "{}", UUID.randomUUID(), null, null), // same table as two of the failures
            Fixtures.quickAppend(uow, UUID.randomUUID(), 1, null),              // same function as the third
        )
        val ops = when (position) {
            "first" -> listOf(failing) + fillers
            "middle" -> listOf(fillers[0], failing, fillers[1], fillers[2])
            else -> fillers + failing
        }
        ops.forEach { uow.add(it) }
        uow.build()
        return Triple(uow, ops.indexOf(failing), uow.pages[0].sql)
    }
}
