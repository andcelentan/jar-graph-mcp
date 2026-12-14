package com.jgraph.analyzer.lambda;

import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The request sent to the FIFO dead-letter queue: the original body, a group, a deduplication id and the reason. No
 * AWS involved: {@link SqsClient} is an interface, and only {@code sendMessage} is implemented.
 */
class SqsDeadLetterQueueTest {

    private static final String QUEUE_URL = "https://sqs.eu-west-1.amazonaws.com/123456789012/analysis-dlq.fifo";

    private final List<SendMessageRequest> sent = new ArrayList<>();
    private final SqsClient sqs = new SqsClient() {
        @Override
        public SendMessageResponse sendMessage(SendMessageRequest request) {
            sent.add(request);
            return SendMessageResponse.builder().messageId("copy-1").build();
        }

        @Override
        public String serviceName() {
            return "sqs";
        }

        @Override
        public void close() {
        }
    };

    @Test
    void shouldCopyTheMessageWithItsReasonIntoTheSameGroup() {
        SQSEvent.SQSMessage message = message("original-1", Map.of("MessageGroupId", "uploads"));

        new SqsDeadLetterQueue(sqs, QUEUE_URL).deadLetter(message, "No class of s3://b/app.jar matches com.acme");

        assertThat(sent).singleElement().satisfies(request -> {
            assertThat(request.queueUrl()).isEqualTo(QUEUE_URL);
            assertThat(request.messageBody()).isEqualTo(message.getBody());
            assertThat(request.messageGroupId()).isEqualTo("uploads");
            // The original id, so FIFO deduplication drops a second copy of the same message
            assertThat(request.messageDeduplicationId()).isEqualTo("original-1");
            assertThat(request.messageAttributes().get(SqsDeadLetterQueue.REASON_ATTRIBUTE).stringValue())
                    .isEqualTo("No class of s3://b/app.jar matches com.acme");
        });
    }

    @Test
    void shouldUseTheAnalysisGroupWhenTheMessageNamesNone() {
        new SqsDeadLetterQueue(sqs, QUEUE_URL).deadLetter(message("original-2", null), "reason");

        assertThat(sent).singleElement().extracting(SendMessageRequest::messageGroupId).isEqualTo("analysis");
    }

    @Test
    void shouldShortenAVeryLongReason() {
        new SqsDeadLetterQueue(sqs, QUEUE_URL).deadLetter(message("original-3", Map.of()), "x".repeat(5000));

        assertThat(sent.getFirst().messageAttributes().get(SqsDeadLetterQueue.REASON_ATTRIBUTE).stringValue())
                .hasSize(1024);
    }

    private static SQSEvent.SQSMessage message(String id, Map<String, String> attributes) {
        SQSEvent.SQSMessage message = new SQSEvent.SQSMessage();
        message.setMessageId(id);
        message.setBody("{\"source\":\"aws.s3\"}");
        message.setAttributes(attributes);
        return message;
    }
}
