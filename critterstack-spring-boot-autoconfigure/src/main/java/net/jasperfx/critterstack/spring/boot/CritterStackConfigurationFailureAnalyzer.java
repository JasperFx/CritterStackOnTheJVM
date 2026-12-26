package net.jasperfx.critterstack.spring.boot;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

class CritterStackConfigurationFailureAnalyzer extends AbstractFailureAnalyzer<CritterStackConfigurationException> {
    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, CritterStackConfigurationException cause) {
        return new FailureAnalysis(cause.getDescription(), cause.getAction(), cause);
    }
}
