package net.jasperfx.marten

/**
 * A read written once and run by name: Marten's `IQueryPlan<T>`, the reusable form of a query (there are no compiled
 * queries on the JVM). A plan is an ordinary class of the application's that holds the query's arguments and reads
 * through the session it is handed; [QuerySession.queryByPlan] runs it.
 *
 * A plan that can also be one item of a batch implements [BatchQueryPlan] as well, as Marten's own plans do
 * ([net.jasperfx.marten.events.FetchStreamPlan], [net.jasperfx.marten.events.FetchStreamStatePlan]).
 */
fun interface QueryPlan<T> {
    /** Read through [session] and return the answer. */
    fun fetch(session: QuerySession): T
}

/**
 * A read that joins a batch: Marten's `IBatchQueryPlan<T>`. [fetch] enlists the plan's reads in [batch] and returns
 * the result that holds the answer once the batch has run; [QueryBatch.queryByPlan] runs it.
 */
fun interface BatchQueryPlan<T> {
    /** Enlist this plan's reads in [batch]. */
    fun fetch(batch: QueryBatch): BatchResult<T>
}
