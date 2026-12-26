package net.jasperfx.critterstack.spring.boot;

/** Who owns the transaction of the starter's {@code CommandPipeline}: {@code critterstack.transactions.mode}. */
public enum TransactionMode {
    /**
     * Mode A, the default, as in plain Java: the store starts, commits and retries its own transactions. A command
     * called inside a Spring transaction on the same {@code DataSource} is refused.
     */
    OWNED,

    /**
     * Mode B: the pipeline starts a Spring transaction for each command, so that other Spring-managed work on the same
     * {@code DataSource} joins it, and still retries. It refuses to run inside a transaction.
     */
    SPRING_STARTED,

    /**
     * Mode C: the store's work joins the transaction of the calling {@code @Transactional} method, and nothing is
     * retried. A {@code DocumentSession} for the current transaction can be injected in this mode only.
     */
    JOINED
}
