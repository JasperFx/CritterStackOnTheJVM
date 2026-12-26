package net.jasperfx.critterstack.spring.boot;

import net.jasperfx.marten.SessionTimeoutNotConfiguredException;
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/** Says how to set the session timeout the store's default retry rules need, in a Boot application's terms. */
class SessionTimeoutFailureAnalyzer extends AbstractFailureAnalyzer<SessionTimeoutNotConfiguredException> {
    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, SessionTimeoutNotConfiguredException cause) {
        return new FailureAnalysis(cause.getMessage(),
            """
            Choose one of:
                - set the timeout for the database role: alter role <the store's role> set idle_in_transaction_session_timeout = '30s'
                - set it for the pool's connections: spring.datasource.hikari.data-source-properties.options=-c idle_in_transaction_session_timeout=30s
                - set critterstack.write-retry-rules=marten-parity, which does not need it and retries less""",
            cause);
    }
}
