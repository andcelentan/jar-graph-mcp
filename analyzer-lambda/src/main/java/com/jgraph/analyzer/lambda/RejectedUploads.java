package com.jgraph.analyzer.lambda;

import com.amazonaws.services.lambda.runtime.events.SQSEvent;

/**
 * Where uploads that can never be analyzed go: the dead-letter queue in AWS, a fake in tests.
 * <p>
 * Retrying them cannot help, since the archive and its metadata do not change between attempts, and in a FIFO queue
 * with one message group every later upload would wait behind them. So the handler moves them at once, instead of
 * letting SQS retry them until its redrive policy does.
 */
interface RejectedUploads {

    /**
     * Sends a copy of the message, with the reason, to the dead-letter queue. Returns only once the copy is stored:
     * if it throws, the original message must stay in the queue, so that it is not lost.
     */
    void deadLetter(SQSEvent.SQSMessage message, String reason);
}
