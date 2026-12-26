package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.QuerySession;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.analyzer.AbstractInjectionFailureAnalyzer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;

/**
 * Explains why there is no {@code DocumentSession} to inject outside the transaction mode {@code joined}. Ahead of
 * Boot's analyzer, whose advice (define a bean) would share one session between threads.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
class NoDocumentSessionFailureAnalyzer extends AbstractInjectionFailureAnalyzer<NoSuchBeanDefinitionException> {
    private final Environment environment;

    NoDocumentSessionFailureAnalyzer(Environment environment) { this.environment = environment; }

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, NoSuchBeanDefinitionException cause, String description) {
        Class<?> type = cause.getResolvableType() == null ? null : cause.getResolvableType().resolve();
        if (cause.getNumberOfBeansFound() != 0 || type == null || !QuerySession.class.isAssignableFrom(type)) return null;
        String mode = environment.getProperty("critterstack.transactions.mode", "owned");
        if (mode.equalsIgnoreCase("joined")) return null; // something else is missing, the store for one
        return new FailureAnalysis(
            (description != null ? description : "A component") + " required a " + type.getSimpleName() + ", and there is none to inject while critterstack.transactions.mode is '"
                + mode + "'. A session belongs to one unit of work and to one thread, so in this mode whoever needs one opens it.",
            """
            Choose one of:
                - inject the DocumentStore and open a session where it is needed: try (var session = store.lightweightSession()) { ... session.saveChanges(); }
                - inject the CommandPipeline, which hands a session to the handler of each command
                - set critterstack.transactions.mode=joined, where the injected DocumentSession is the one of the current @Transactional method""",
            cause);
    }
}
