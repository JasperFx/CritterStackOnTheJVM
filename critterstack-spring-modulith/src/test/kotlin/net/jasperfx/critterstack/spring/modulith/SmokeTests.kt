package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.weasel.*

import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions

import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

class SmokeTests {
    companion object { @JvmStatic @BeforeAll fun schema() { PipelineStore.reset(); Toxi.clear() } }

    @Test
    fun mode_b_with_modulith_commits_events_and_publications_together() {
        SpringCtx.start().use { ctx ->
            val ds = ctx.getBean(DataSource::class.java)
            val p = pipelineFor(ds)
            p.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds)
            p.eventSink = SpringEventSink(ctx)
            val stream = UUID.randomUUID()
            p.handle(Accounts, Accounts.Open(stream))
            p.handle(Accounts, Accounts.Deposit(stream, 5))
            assertEquals(2, Accounts.persisted(stream).events)
            assertEquals(2, Db.scalarLong("select count(*) from event_publication where serialized_event like ?", "%$stream%"))
            val rec = ctx.getBean(Recorder::class.java)
            val deadline = System.currentTimeMillis() + 5000
            while (rec.received.count { it.stream == stream } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(2, rec.received.count { it.stream == stream })
        }
    }
}
