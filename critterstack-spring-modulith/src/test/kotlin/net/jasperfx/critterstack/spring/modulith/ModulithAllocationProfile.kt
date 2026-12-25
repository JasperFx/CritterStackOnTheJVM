package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.weasel.*

import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions

import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/**
 * Runs only under async-profiler (-Pasprof=...): mode-B commands with Modulith, so the allocation profile can be
 * attributed by frame (tools/alloc_attribution_spring.py).
 */
class ModulithAllocationProfile {
    @Test
    fun profile_mode_b_with_modulith() {
        assumeTrue(System.getProperty("spike.profile") == "true")
        PipelineStore.reset()
        SpringCtx.start(proxied = false, maxPool = 4).use { ctx ->
            val ds = ctx.getBean(DataSource::class.java)
            val p = PipelineStore.pipeline(ds, PipelineOptions.builder().stateFromSnapshot(true).build())
            p.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds)
            p.eventSink = SpringEventSink(ctx)
            val stream = UUID.randomUUID().also { PipelineStore.pipeline(ds).handle(Accounts, Accounts.Open(it)) }
            repeat(8_000) { p.handle(Accounts, Accounts.Deposit(stream, it + 1L)) }
        }
    }
}
