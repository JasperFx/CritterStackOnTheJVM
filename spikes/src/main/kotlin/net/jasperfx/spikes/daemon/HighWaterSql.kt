package net.jasperfx.spikes.daemon

import net.jasperfx.marten.storage.SqlHoles
import net.jasperfx.marten.storage.SqlResources
import net.jasperfx.weasel.Identifier

/**
 * The statements of Marten 10.7.0's high-water detection, for one schema. The text is Marten's; three things differ
 * in how it is sent. A `?` stands where Npgsql has a named parameter, and a parameter Marten names several times is
 * bound several times. A `?` that is an operator does not occur. Marten's comments inside the SQL are left out.
 */
internal class HighWaterSql(schema: Identifier) {
    private val holes = SqlHoles().identifier("databaseSchema", schema)
    private fun sql(template: String): String = SqlResources.render(template.trimIndent(), holes)

    /** `HighWaterStatisticsDetector`: every reading under one snapshot, and always one row. */
    val statistics = sql(
        """
        select
          (select last_value from {databaseSchema}.mt_events_sequence) as highest_sequence,
          transaction_timestamp() as "timestamp",
          pg_snapshot_xmax(pg_current_snapshot())::text::bigint as current_xmax,
          p.last_seq_id,
          p.last_updated,
          (select case when is_called then last_value else last_value - 1 end from {databaseSchema}.mt_events_sequence) as allocated_high,
          f.last_seq_id as fence_allocated_high,
          f.last_updated as fence_observed_at,
          g.last_seq_id as stuck_gap_mark,
          g.last_updated as stuck_gap_first_observed
        from (values (1)) as one(x)
        left join {databaseSchema}.mt_event_progression p
          on p.name = 'HighWaterMark'
        left join {databaseSchema}.mt_event_progression f
          on f.name = 'HighWaterAllocationFence'
        left join {databaseSchema}.mt_event_progression g
          on g.name = 'HighWaterStuckGap'
        """,
    )

    /** `GapDetector`: one statement, so that the three readings are of one snapshot (marten#4953). */
    val gapWalk = sql(
        """
        select
          (select min(seq_id) from {databaseSchema}.mt_events where seq_id > ?) as first_after,
          (select seq_id
           from (select seq_id, lead(seq_id) over (order by seq_id) as next_seq
                 from {databaseSchema}.mt_events where seq_id >= ?) gaps
           where next_seq is not null and next_seq - seq_id > 1
           order by seq_id
           limit 1) as gap_edge,
          (select max(seq_id) from {databaseSchema}.mt_events where seq_id >= ?) as max_seq
        """,
    )

    val committedCeiling = sql("select coalesce(max(seq_id), 0) from {databaseSchema}.mt_events")

    val mark = sql("select {databaseSchema}.mt_mark_event_progression('HighWaterMark', ?);")

    val refreshMark = sql(
        "update {databaseSchema}.mt_event_progression set last_updated = transaction_timestamp() where name = 'HighWaterMark'",
    )

    val persistAllocationFence = sql(
        """
        insert into {databaseSchema}.mt_event_progression(name, last_seq_id, last_updated)
        select 'HighWaterAllocationFence', alloc.high, transaction_timestamp()
        from (select case when is_called then last_value else last_value - 1 end as high
              from {databaseSchema}.mt_events_sequence) alloc
        where alloc.high <= ?
        on conflict (name) do update
           set last_seq_id = excluded.last_seq_id, last_updated = excluded.last_updated
         where excluded.last_updated > {databaseSchema}.mt_event_progression.last_updated
        """,
    )

    val persistStuckGap = sql(
        """
        insert into {databaseSchema}.mt_event_progression(name, last_seq_id, last_updated)
        values ('HighWaterStuckGap', ?, transaction_timestamp())
        on conflict (name) do update
           set last_seq_id = excluded.last_seq_id, last_updated = excluded.last_updated
         where {databaseSchema}.mt_event_progression.last_seq_id <> excluded.last_seq_id
        """,
    )

    val markWithSkip = sql("select {databaseSchema}.mt_mark_progression_with_skip('HighWaterMark', ?, ?);")

    /** Why a skip was made and which numbers it went over: `TryMarkHighWaterSkippingHandler`'s second statement. */
    val explainSkip = sql(
        """
        update {databaseSchema}.mt_high_water_skips
           set reason = ?, gaps = (select coalesce(array_agg(p.v order by g.lo, p.k), '{}'::bigint[])
         from (select w.prev + 1 as lo, w.seq_id - 1 as hi
               from (select s.seq_id, coalesce(lag(s.seq_id) over (order by s.seq_id), ?::bigint) as prev
                     from (select e.seq_id from {databaseSchema}.mt_events e
                           where e.seq_id > ?::bigint and e.seq_id <= ?::bigint
                           union all select ?::bigint + 1) s) w
               where w.seq_id - w.prev > 1) g
         cross join lateral (values (g.lo, 0), (g.hi, 1)) as p(v, k))
         where ending_sequence = ? and tenant_id = ''
           and starting_sequence = ? and gaps is null;
        """,
    )

    /**
     * `GapLivenessProbe`: whether a transaction that may still fill the gap is alive. In the order of the text:
     * the allocation fence, the daemon's lock ids, the first sighting, the schema, the first sighting, the `xmax` at
     * the sighting, and the first sighting twice more.
     */
    val gapLiveness = sql(
        """
        with quiescent as (
          select a.pid, a.backend_xid
            from pg_stat_activity a
           where a.pid <> pg_backend_pid()
             and a.state in ('idle in transaction', 'idle in transaction (aborted)')
             and a.state_change < ?
        ),
        own_daemon_locks as (
          select a.pid, a.backend_xid
            from pg_locks l
            join pg_stat_activity a on a.pid = l.pid
           where l.locktype = 'advisory'
             and l.granted
             and l.pid <> pg_backend_pid()
             and l.objsubid = 1
             and ((l.classid::bigint << 32) | l.objid::bigint) = any(?)
             and l.database = (select d.oid from pg_database d where d.datname = current_database())
             and a.backend_xid is null
        ),
        excluded as (
          select pid, backend_xid from quiescent
          union
          select pid, backend_xid from own_daemon_locks
        ),
        local_xids as (
          select l.transactionid::text::bigint as xid
            from pg_locks l
            join pg_stat_activity a on a.pid = l.pid
           where l.locktype = 'transactionid'
             and l.granted
             and l.mode = 'ExclusiveLock'
             and a.datname = current_database()
          union
          select p.transaction::text::bigint as xid
            from pg_prepared_xacts p
           where p.database = current_database()
        )
        select
          (select count(*)
             from pg_locks l
             join pg_stat_activity a on a.pid = l.pid
            where l.locktype = 'relation'
              and l.granted
              and l.mode = 'RowExclusiveLock'
              and l.pid <> pg_backend_pid()
              and l.database = (select d.oid from pg_database d where d.datname = current_database())
              and a.xact_start <= ?
              and l.pid not in (select e.pid from excluded e)
              and l.relation in (select c.oid
                                   from pg_class c
                                   join pg_namespace n on n.oid = c.relnamespace
                                  where n.nspname = ?
                                    and c.relname like 'mt_events%'
                                    and c.relkind in ('r', 'p'))) as old_lock_holders,
          (select count(*)
             from pg_stat_activity a
            where a.datname = current_database()
              and a.pid <> pg_backend_pid()
              and a.backend_type = 'client backend'
              and a.xact_start is not null
              and a.xact_start <= ?
              and a.pid not in (select e.pid from excluded e)) as older_transactions,
          (select count(*)
             from pg_snapshot_xip(pg_current_snapshot()) as xip(xid)
            where xip.xid::text::bigint < ?
              and mod(xip.xid::text::bigint, 4294967296) in (select l.xid from local_xids l)
              and mod(xip.xid::text::bigint, 4294967296) not in
                  (select e.backend_xid::text::bigint from excluded e where e.backend_xid is not null)) as older_write_xids,
          (select count(*)
             from pg_stat_activity a
            where a.datname = current_database()
              and a.pid <> pg_backend_pid()
              and a.backend_type = 'client backend'
              and a.xact_start is not null
              and a.xact_start <= ?
              and a.pid in (select q.pid from quiescent q)) as quiescent_ignored,
          (select count(*)
             from pg_stat_activity a
            where a.datname = current_database()
              and a.pid <> pg_backend_pid()
              and a.backend_type = 'client backend'
              and a.xact_start is not null
              and a.xact_start <= ?
              and a.pid in (select o.pid from own_daemon_locks o)) as daemon_lock_ignored
        """,
    )
}
