package com.jgraph.analyzer.lambda;

/**
 * An upload that cannot be analyzed as it is (no package filter, not an archive, no matching class): retrying will not
 * help, so after its attempts the message ends in the dead-letter queue, where it can be read. The graph is untouched.
 */
public final class AnalysisRejectedException extends RuntimeException {

    AnalysisRejectedException(String message) {
        super(message);
    }
}
