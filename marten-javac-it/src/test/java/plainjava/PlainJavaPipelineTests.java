package plainjava;

import net.jasperfx.marten.CommandPipeline;
import net.jasperfx.marten.CommandResult;
import net.jasperfx.marten.Decider;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.NewEvent;
import net.jasperfx.marten.PipelineOptions;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.weasel.AttemptContext;
import net.jasperfx.weasel.CallerOwnedTransaction;
import net.jasperfx.weasel.CommandKind;
import net.jasperfx.weasel.ConnectionWork;
import net.jasperfx.weasel.DomainException;
import net.jasperfx.weasel.Outcome;
import net.jasperfx.weasel.Phase;
import net.jasperfx.weasel.StoreObserver;
import net.jasperfx.weasel.TransactionStrategy;
import net.jasperfx.weasel.WriteRetryRules;
import net.jasperfx.weasel.connections.HikariDataSources;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #10, done-when: plain Java (javac, no Kotlin compiler, no HikariCP) configures the command pipeline through the
 * builders and a TransactionStrategy of its own, and runs commands against PostgreSQL. Since #33 the pipeline is built
 * on a store, here one in the schema {@code plain_java_pipeline}, and runs each attempt on a session.
 */
class PlainJavaPipelineTests {
    private static final String SCHEMA = "plain_java_pipeline";
    private static DataSource dataSource;
    private static DocumentStore store;

    /**
     * The spike's database: latest on 15432, 15 on 15433 with -Dspike.pg=15, the name from SPIKE_DATABASE. The store
     * creates its event tables in its own schema at the first command.
     */
    @BeforeAll
    static void schema() throws SQLException {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String database = System.getenv("SPIKE_DATABASE") == null || System.getenv("SPIKE_DATABASE").isBlank() ? "spike" : System.getenv("SPIKE_DATABASE");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000"); // the store's startup check asks for it
        dataSource = ds;
        try (Connection c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("drop schema if exists " + SCHEMA + " cascade"); // sql-gate: a constant
        }
        store = StoreOptions.builder(ds).databaseSchemaName(SCHEMA).buildStore();
    }

    // ---- a decider written in Java: a bank account ----

    sealed interface Command permits Open, Deposit {
        UUID stream();
    }

    record Open(UUID stream) implements Command { }

    record Deposit(UUID stream, long amount) implements Command { }

    record Account(boolean opened, long balance) { }

    static final class NotOpen extends DomainException {
        NotOpen(String message) { super(message, null); }
    }

    static final class Accounts implements Decider<Command, Account> {
        private static final Pattern AMOUNT = Pattern.compile("\"amount\":\\s*(-?\\d+)");

        @Override public UUID streamId(Command command) { return command.stream(); }

        @Override public Account initial() { return new Account(false, 0); }

        @Override
        public Account evolve(Account state, String type, String json) {
            return switch (type) {
                case "opened" -> new Account(true, state.balance());
                case "deposited" -> {
                    Matcher m = AMOUNT.matcher(json);
                    if (!m.find()) throw new IllegalStateException(json);
                    yield new Account(state.opened(), state.balance() + Long.parseLong(m.group(1)));
                }
                default -> state;
            };
        }

        @Override
        public List<NewEvent> decide(Command command, Account state) {
            return switch (command) {
                case Open o -> state.opened() ? List.of() : List.of(new NewEvent("opened", "{}"));
                case Deposit d -> {
                    if (!state.opened()) throw new NotOpen("account " + d.stream() + " is not open");
                    yield List.of(new NewEvent("deposited", "{\"amount\":" + d.amount() + "}"));
                }
            };
        }
        // snapshot, fromSnapshot and snapshotTable keep their defaults (Kotlin interface defaults are JVM defaults).
    }

    /**
     * A TransactionStrategy written in Java: its own pool checkout per attempt, autocommit off, commit and rollback by
     * the strategy, phases kept on the context. What OwnedTransactions does, minus the ambient guard, plus counters.
     */
    static final class CountingStrategy implements TransactionStrategy {
        private final DataSource ds;
        final AtomicInteger transactions = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();

        CountingStrategy(DataSource ds) { this.ds = ds; }

        @Override
        public <R> R inTransaction(AttemptContext ctx, int attempt, ConnectionWork<R> work) throws SQLException {
            transactions.incrementAndGet();
            if (ctx.afterCommitActions != null) ctx.afterCommitActions.clear();
            ctx.phase = Phase.Acquire;
            ctx.observer.phaseStarted(Phase.Acquire, attempt);
            try (Connection c = ds.getConnection()) {
                try {
                    ctx.phase = Phase.Begin;
                    c.setAutoCommit(false);
                    ctx.phase = Phase.Execute;
                    ctx.observer.phaseStarted(Phase.Execute, attempt);
                    R result = work.run(c);
                    ctx.observer.phaseStarted(Phase.Commit, attempt);
                    ctx.phase = Phase.Commit;
                    c.commit();
                    commits.incrementAndGet();
                    ctx.phase = Phase.AfterCommit;
                    if (ctx.afterCommitActions != null) {
                        for (Runnable action : ctx.afterCommitActions) action.run();
                        ctx.afterCommitActions.clear();
                    }
                    return result;
                } catch (RuntimeException | SQLException e) {
                    if (ctx.phase != Phase.AfterCommit) {
                        c.rollback();
                        rollbacks.incrementAndGet();
                    }
                    throw e;
                }
            }
        }

        @Override
        public <R> R read(int attempt, ConnectionWork<R> work) throws SQLException {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(true);
                return work.run(c);
            }
        }

        @Override
        public void afterCommit(AttemptContext ctx, Runnable action) {
            if (ctx.afterCommitActions == null) ctx.afterCommitActions = new ArrayList<>(2);
            ctx.afterCommitActions.add(action);
        }

        @Override
        public boolean ownsTransaction() { return true; }
    }

    /** A StoreObserver written in Java: overrides only what it needs. */
    static final class Counts implements StoreObserver {
        final AtomicInteger started = new AtomicInteger();
        final AtomicInteger committed = new AtomicInteger();
        final AtomicInteger flushes = new AtomicInteger();
        final AtomicInteger handedOver = new AtomicInteger();
        final List<String> fetched = new ArrayList<>();
        final List<Outcome> failedAttempts = new ArrayList<>();
        final List<Outcome> gaveUp = new ArrayList<>();

        @Override public void commandStarted(CommandKind kind) { assertEquals(CommandKind.Command, kind); started.incrementAndGet(); }
        @Override public void flushed(CommandKind kind, int pages, int operations) { flushes.incrementAndGet(); }
        @Override public void attemptFailed(CommandKind kind, int attempt, Outcome outcome, Throwable failure) { failedAttempts.add(outcome); }
        @Override public void committed(CommandKind kind, int attempts, long elapsedNanos) { committed.incrementAndGet(); }
        @Override public void commandFailed(CommandKind kind, int attempts, Outcome outcome, Throwable failure) { gaveUp.add(outcome); }
        @Override public void commandHandedOver(CommandKind kind, int attempts, long elapsedNanos) { handedOver.incrementAndGet(); }
        @Override public void fetchedForWriting(Class<?> aggregateType, String plan, int eventsReplayed) { fetched.add(plan + " " + eventsReplayed); }
    }

    private static long events(UUID stream) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("select count(*) from " + SCHEMA + ".mt_events where stream_id = ?")) { // sql-gate: a constant
            ps.setObject(1, stream);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    @Test
    void the_pipeline_is_configured_through_the_builders_and_a_java_transaction_strategy() throws SQLException {
        CountingStrategy strategy = new CountingStrategy(dataSource);
        Counts counts = new Counts();
        PipelineOptions options = PipelineOptions.builder()
            .maxAttempts(5)
            .conflictBaseDelayMs(1)
            .build();
        CommandPipeline pipeline = CommandPipeline.builder(store)
            .options(options)
            .rules(WriteRetryRules.Default)
            .transactionStrategy(strategy)
            .observer(counts)
            .build();

        UUID stream = UUID.randomUUID();
        pipeline.handle(new Accounts(), new Open(stream));
        CommandResult deposit = pipeline.handle(new Accounts(), new Deposit(stream, 5));

        assertEquals(2, deposit.version);
        assertEquals(1, deposit.attempts);
        assertEquals(2, events(stream));
        assertEquals(2, strategy.transactions.get());
        assertEquals(2, strategy.commits.get());
        assertEquals(2, counts.started.get());
        assertEquals(2, counts.flushes.get());
        assertEquals(2, counts.committed.get());
        assertSame(options, pipeline.options);
        assertEquals(5, pipeline.options.getMaxAttempts());
    }

    @Test
    void a_version_conflict_is_re_run_through_the_java_strategy() throws SQLException {
        CountingStrategy strategy = new CountingStrategy(dataSource);
        Counts counts = new Counts();
        CommandPipeline pipeline = CommandPipeline.builder(store).transactionStrategy(strategy).observer(counts).build();
        CommandPipeline interfering = new CommandPipeline(store, PipelineOptions.DEFAULTS);
        UUID stream = UUID.randomUUID();
        pipeline.handle(new Accounts(), new Open(stream));
        // A test hook is a Java lambda too: on attempt 1, another command appends to the stream before ours does.
        pipeline.beforeAppend = (attempt, connection) -> {
            if (attempt == 1) interfering.handle(new Accounts(), new Deposit(stream, 1000));
        };
        CommandResult r = pipeline.handle(new Accounts(), new Deposit(stream, 7));
        assertEquals(2, r.attempts);
        assertEquals(3, r.version);
        assertEquals(List.of(Outcome.Conflict), counts.failedAttempts);
        assertEquals(1, strategy.rollbacks.get());
        assertEquals(3, events(stream));
    }

    @Test
    void a_refused_command_is_attempted_once_and_reported() {
        Counts counts = new Counts();
        CommandPipeline pipeline = CommandPipeline.builder(store).observer(counts).build();
        assertThrows(NotOpen.class, () -> pipeline.handle(new Accounts(), new Deposit(UUID.randomUUID(), 1)));
        assertEquals(List.of(Outcome.Deterministic), counts.failedAttempts);
        assertEquals(List.of(Outcome.Deterministic), counts.gaveUp);
    }

    @Test
    void a_command_joins_the_callers_own_jdbc_transaction() throws SQLException {
        Counts counts = new Counts();
        CommandPipeline pipeline = CommandPipeline.builder(store).observer(counts).build();
        UUID stream = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            CallerOwnedTransaction tx = new CallerOwnedTransaction(c);
            pipeline.handle(new Accounts(), new Open(stream), tx);
            pipeline.handle(new Accounts(), new Deposit(stream, 3), tx);
            assertEquals(0, events(stream), "the caller has not committed");
            assertEquals(0, counts.committed.get());
            assertEquals(2, counts.handedOver.get(), "both returned in a transaction that is still open");
            tx.commit();
        }
        assertEquals(2, events(stream));
        assertEquals(2, counts.committed.get());
    }

    @Test
    void a_session_handler_written_as_a_java_lambda_is_given_the_session_and_its_work_is_saved() throws SQLException {
        CommandPipeline pipeline = CommandPipeline.builder(store).build();
        UUID stream = UUID.randomUUID();
        pipeline.handle(new Accounts(), new Open(stream));

        Integer queued = pipeline.execute(stream, (id, session) -> {
            session.queueSqlCommand("update " + SCHEMA + ".mt_streams set type = ? where id = ?", "account", id); // sql-gate: a constant
            return session.getPendingChanges().operations().size();
        });

        assertEquals(1, queued);
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("select type from " + SCHEMA + ".mt_streams where id = ?")) { // sql-gate: a constant
            ps.setObject(1, stream);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("account", rs.getString(1));
            }
        }
    }

    @Test
    void hikari_is_optional_and_its_absence_is_handled() {
        // assertNoHikari proves the classpath; this proves weasel runs on it, and says so when asked for a pool.
        assertFalse(HikariDataSources.getAvailable());
        assertFalse(HikariDataSources.softEvict(dataSource));
        assertFalse(HikariDataSources.isClosedPool(dataSource));
        assertNull(HikariDataSources.jdbcUrlOf(dataSource));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> HikariDataSources.create("jdbc:postgresql://localhost/x", new java.util.Properties()));
        assertTrue(e.getMessage().contains("com.zaxxer:HikariCP"));
    }
}
