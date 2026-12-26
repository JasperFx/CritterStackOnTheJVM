package net.jasperfx.critterstack.spring

/**
 * A Spring transaction could not commit because of the store's work in it, and was rolled back: the
 * [TransactionBoundSession] could not be written, or work of the store had failed earlier and the application swallowed
 * the exception. The [cause] says why. A flush that fails with an unchecked exception of the session's own, a
 * `ConcurrencyException` for instance, reaches the caller as that exception and not as this one.
 *
 * **Do not make it a Spring `TransactionException`,** and do not throw `UnexpectedRollbackException` in its place. Measured
 * (#11, Spring Framework 7.1.1): Spring takes one thrown from `beforeCommit` for a `COMMIT` that failed and does not roll
 * back, and what the transaction had written is committed when the connection is given back (`docs/spring/README.md`).
 */
class SessionFlushException(message: String, cause: Throwable) : RuntimeException(message, cause)
