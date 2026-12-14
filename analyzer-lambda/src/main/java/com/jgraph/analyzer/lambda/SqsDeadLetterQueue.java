package com.jgraph.analyzer.lambda;

import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.util.Map;
import java.util.Objects;

/**
 * Sends rejected uploads to the FIFO dead-letter queue of the analysis queue, where SQS also moves the messages that
 * failed every attempt. The {@value #REASON_ATTRIBUTE} attribute tells the two apart.
 */
final class SqsDeadLetterQueue implements RejectedUploads {

    /** Environment variable holding the URL of the dead-letter queue, set by the infrastructure. */
    static final String QUEUE_URL_VARIABLE = "ANALYSIS_DLQ_URL";
    /** Message attribute with the reason of a rejection; absent on messages SQS moved after failed attempts. */
    static final String REASON_ATTRIBUTE = "rejection-reason";
    /** Attributes and group id of SQS messages as Lambda delivers them. */
    private static final String GROUP_ID = "MessageGroupId";
    private static final String DEFAULT_GROUP = "analysis";
    /** Keeps the attribute readable in the console; the full message is in the function's log. */
    private static final int MAX_REASON_LENGTH = 1024;

    private final SqsClient sqs;
    private final String queueUrl;

    SqsDeadLetterQueue(SqsClient sqs, String queueUrl) {
        this.sqs = Objects.requireNonNull(sqs, "sqs");
        this.queueUrl = Objects.requireNonNull(queueUrl, "queueUrl");
    }

    /**
     * @throws IllegalStateException if {@value #QUEUE_URL_VARIABLE} is not set: the function then fails at startup,
     *                               before taking any message, instead of dropping the first rejection
     */
    static SqsDeadLetterQueue fromEnvironment() {
        String queueUrl = System.getenv(QUEUE_URL_VARIABLE);
        if (queueUrl == null || queueUrl.isBlank()) {
            throw new IllegalStateException("Missing setting: set " + QUEUE_URL_VARIABLE
                    + " to the URL of the dead-letter queue of the analysis queue");
        }
        return new SqsDeadLetterQueue(
                SqsClient.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build(), queueUrl.strip());
    }

    @Override
    public void deadLetter(SQSEvent.SQSMessage message, String reason) {
        String groupId = message.getAttributes() == null
                ? DEFAULT_GROUP
                : message.getAttributes().getOrDefault(GROUP_ID, DEFAULT_GROUP);
        SendMessageRequest request = SendMessageRequest.builder()
                .queueUrl(queueUrl)
                .messageBody(message.getBody())
                .messageGroupId(groupId)
                // The original id: a copy sent again within five minutes is dropped by FIFO deduplication; a later
                // resend (if the function failed after sending) leaves a duplicate, never a loss
                .messageDeduplicationId(message.getMessageId())
                .messageAttributes(Map.of(REASON_ATTRIBUTE, MessageAttributeValue.builder()
                        .dataType("String")
                        .stringValue(truncate(reason))
                        .build()))
                .build();
        sqs.sendMessage(request);
    }

    private static String truncate(String reason) {
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH);
    }
}
