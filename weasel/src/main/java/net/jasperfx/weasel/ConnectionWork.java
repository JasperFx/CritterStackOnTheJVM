package net.jasperfx.weasel;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * The work a {@link TransactionStrategy} runs on the connection it supplies: one attempt of a unit of work, a command,
 * or a batched read. Written in Java on purpose (#10): a Java lambda that calls JDBC compiles without wrapping
 * {@link SQLException}, and nothing Kotlin-only (function types, {@code inline}) is in the signature.
 *
 * @param <R> what the work returns; {@code Void} and {@code null} for none.
 */
@FunctionalInterface
public interface ConnectionWork<R> {
    /**
     * Do the work on {@code connection}. The strategy owns the connection: never close it, commit it or roll it back.
     */
    R run(Connection connection) throws SQLException;
}
