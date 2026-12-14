package com.jgraph.analyzer.lambda;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * The archive an upload put in S3, as named by the "Object Created" event that S3 sends to EventBridge and EventBridge
 * forwards, unchanged, as the body of an SQS message (ADR-0014).
 */
record UploadedArchive(String bucket, String key) {

    private static final Set<String> ARCHIVE_EXTENSIONS = Set.of(".jar", ".war", ".ear");

    UploadedArchive {
        Objects.requireNonNull(bucket, "bucket");
        Objects.requireNonNull(key, "key");
    }

    /**
     * @throws IllegalArgumentException if the body is not an S3 "Object Created" event naming a bucket and a key
     */
    static UploadedArchive fromEventBridgeEvent(String body, ObjectMapper json) {
        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("The message is not JSON: " + e.getOriginalMessage(), e);
        }
        String source = event.path("source").asText();
        String detailType = event.path("detail-type").asText();
        if (!"aws.s3".equals(source) || !"Object Created".equals(detailType)) {
            throw new IllegalArgumentException("Not an S3 \"Object Created\" event: source '" + source
                    + "', detail-type '" + detailType + "'");
        }
        String bucket = event.path("detail").path("bucket").path("name").asText();
        String key = event.path("detail").path("object").path("key").asText();
        if (bucket.isBlank() || key.isBlank()) {
            throw new IllegalArgumentException("The event names no bucket or no object key");
        }
        return new UploadedArchive(bucket, key);
    }

    /** Whether the key names a {@code .jar}, {@code .war} or {@code .ear}, the archives the analyzer reads. */
    boolean isArchive() {
        String lowerCaseKey = key.toLowerCase(Locale.ROOT);
        return ARCHIVE_EXTENSIONS.stream().anyMatch(lowerCaseKey::endsWith);
    }

    /** The last segment of the key, e.g. {@code app.jar} for {@code uploads/app.jar}. */
    String fileName() {
        return key.substring(key.lastIndexOf('/') + 1);
    }

    @Override
    public String toString() {
        return "s3://" + bucket + "/" + key;
    }
}
