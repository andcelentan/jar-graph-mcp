package com.jgraph.analyzer.lambda;

/**
 * An upload that cannot be analyzed as it is (no package filter, not an archive, no matching class, not an S3 event):
 * retrying will not help, so the handler moves the message to the dead-letter queue at once, with this message as the
 * reason. The graph is untouched.
 */
public final class AnalysisRejectedException extends RuntimeException {

    AnalysisRejectedException(String message) {
        super(message);
    }
}
