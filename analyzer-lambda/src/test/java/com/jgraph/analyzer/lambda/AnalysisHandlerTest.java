package com.jgraph.analyzer.lambda;

import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.jgraph.analyzer.model.AnalysisResult;
import com.jgraph.analyzer.parser.ArchiveFixture;
import com.jgraph.analyzer.parser.TestJars;
import com.jgraph.analyzer.repository.GraphRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.exceptions.ServiceUnavailableException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The handler against a fake S3, a fake dead-letter queue and a recording repository: an upload that cannot be analyzed
 * is refused before the graph is touched and moved at once to the dead-letter queue with its reason, any other failure
 * is thrown so the message goes back to the queue, and the downloaded archive never stays in {@code /tmp}.
 */
class AnalysisHandlerTest {

    private static final String FIXTURE_PACKAGE = "com.jgraph.analyzer.parser";

    @TempDir
    Path tempDir;

    private Path workDirectory;
    private Path uploadedJar;
    private final FakeArchiveStore store = new FakeArchiveStore();
    private final RecordingDeadLetterQueue deadLetters = new RecordingDeadLetterQueue();
    private final RecordingRepository repository = new RecordingRepository();
    private Optional<String> defaultInclude = Optional.empty();

    @BeforeEach
    void createUpload() throws IOException {
        workDirectory = Files.createDirectory(tempDir.resolve("work"));
        uploadedJar = TestJars.createJar(tempDir.resolve("app.jar"),
                ArchiveFixture.OrderService.class, ArchiveFixture.PaymentGateway.class);
    }

    @Test
    void shouldAnalyzeTheUploadWithThePackagesNamedInItsMetadata() {
        store.metadata.put("include", FIXTURE_PACKAGE);

        handler().handleRequest(event("uploads/app.jar"), null);

        assertThat(store.requested).containsExactly(new UploadedArchive("jar-graph-uploads", "uploads/app.jar"));
        assertThat(repository.calls).containsExactly("verifyConnectivity", "initSchema", "deleteAll", "save", "close");
        assertThat(repository.saved.classes()).hasSize(2);
        assertThat(workDirectory).isEmptyDirectory();
        assertThat(deadLetters.reasons).isEmpty();
    }

    @Test
    void shouldFallBackToTheConfiguredPackagesWhenTheUploadNamesNone() {
        defaultInclude = Optional.of(FIXTURE_PACKAGE);

        handler().handleRequest(event("app.jar"), null);

        assertThat(repository.calls).contains("save");
    }

    @Test
    void shouldPreferThePackagesOfTheUploadToTheConfiguredOnes() {
        store.metadata.put("include", "com.nonexistent");
        defaultInclude = Optional.of(FIXTURE_PACKAGE);

        handler().handleRequest(event("app.jar"), null);

        assertThat(deadLetters.reasons).singleElement().asString().contains("matches com.nonexistent");
        assertThat(repository.calls).doesNotContain("deleteAll");
    }

    @Test
    void shouldMoveAnUploadWithoutPackagesToTheDeadLetterQueueBeforeOpeningTheGraph() {
        SQSEvent event = event("app.jar");

        handler().handleRequest(event, null);

        assertThat(deadLetters.messages).containsExactly(event.getRecords().getFirst());
        assertThat(deadLetters.reasons).singleElement().asString()
                .contains("--metadata include=")
                .contains("ANALYZER_INCLUDE");
        assertThat(repository.opened).isFalse();
        assertThat(workDirectory).isEmptyDirectory();
    }

    @Test
    void shouldRefuseAnInvalidPackageFilter() {
        store.metadata.put("include", "com/acme");

        handler().handleRequest(event("app.jar"), null);

        assertThat(deadLetters.reasons).singleElement().asString().contains("Invalid package filter");
        assertThat(repository.opened).isFalse();
    }

    @Test
    void shouldRefuseAnObjectThatIsNotAnArchiveWithoutDownloadingIt() {
        handler().handleRequest(event("notes.txt"), null);

        assertThat(deadLetters.reasons).singleElement().asString().contains("Not a .jar, .war or .ear");
        assertThat(store.requested).isEmpty();
    }

    @Test
    void shouldLeaveTheGraphAloneWhenNoClassMatches() {
        store.metadata.put("include", "com.nonexistent");

        handler().handleRequest(event("app.jar"), null);

        assertThat(deadLetters.reasons).singleElement().asString().contains("the graph is left as it is");
        assertThat(repository.calls).containsExactly("verifyConnectivity", "close");
        assertThat(workDirectory).isEmptyDirectory();
    }

    @Test
    void shouldFailWhenNeo4jCannotBeReachedSoTheMessageIsRetried() {
        store.metadata.put("include", FIXTURE_PACKAGE);
        repository.unreachable = true;

        assertThatThrownBy(() -> handler().handleRequest(event("app.jar"), null))
                .isInstanceOf(ServiceUnavailableException.class);
        assertThat(repository.calls).containsExactly("verifyConnectivity", "close");
        assertThat(workDirectory).isEmptyDirectory();
        // Transient: SQS retries it, the handler does not dead-letter it
        assertThat(deadLetters.messages).isEmpty();
    }

    @Test
    void shouldKeepARejectedUploadInTheQueueWhenTheDeadLetterQueueCannotStoreIt() {
        deadLetters.unavailable = true;

        // Thrown, so the message is not deleted: it is retried, and never lost
        assertThatThrownBy(() -> handler().handleRequest(event("app.jar"), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dead-letter queue unavailable");
    }

    @Test
    void shouldMoveAMessageThatIsNotAnS3EventToTheDeadLetterQueue() {
        SQSEvent event = sqsEvent("{\"source\":\"aws.ec2\",\"detail-type\":\"EC2 Instance State-change Notification\"}");

        handler().handleRequest(event, null);

        assertThat(deadLetters.reasons).singleElement().asString()
                .contains("Unreadable message message-1")
                .contains("Not an S3 \"Object Created\" event");
        assertThat(repository.opened).isFalse();
    }

    private AnalysisHandler handler() {
        return new AnalysisHandler(store, deadLetters, repository, () -> defaultInclude, workDirectory);
    }

    /** An "Object Created" event as S3 sends it to EventBridge (fields the handler does not read trimmed). */
    private static SQSEvent event(String key) {
        return sqsEvent("""
                {
                  "version": "0",
                  "id": "17793124-05d4-b198-2fde-7ededc63b103",
                  "detail-type": "Object Created",
                  "source": "aws.s3",
                  "account": "123456789012",
                  "time": "2026-12-14T10:00:00Z",
                  "region": "eu-west-1",
                  "resources": ["arn:aws:s3:::jar-graph-uploads"],
                  "detail": {
                    "version": "0",
                    "bucket": {"name": "jar-graph-uploads"},
                    "object": {"key": "%s", "size": 2048, "etag": "b1946ac92492d2347c6235b4d2611184"},
                    "reason": "PutObject"
                  }
                }
                """.formatted(key));
    }

    private static SQSEvent sqsEvent(String body) {
        SQSEvent.SQSMessage message = new SQSEvent.SQSMessage();
        message.setMessageId("message-1");
        message.setBody(body);
        SQSEvent event = new SQSEvent();
        event.setRecords(List.of(message));
        return event;
    }

    /** Copies the archive built for the test, with the metadata the test sets. */
    private final class FakeArchiveStore implements ArchiveStore {

        final Map<String, String> metadata = new HashMap<>();
        final List<UploadedArchive> requested = new ArrayList<>();

        @Override
        public Map<String, String> download(UploadedArchive archive, Path target) throws IOException {
            requested.add(archive);
            Files.copy(uploadedJar, target);
            return Map.copyOf(metadata);
        }
    }

    /** Records what is dead-lettered, or fails like an unreachable queue. */
    private static final class RecordingDeadLetterQueue implements RejectedUploads {

        final List<SQSEvent.SQSMessage> messages = new ArrayList<>();
        final List<String> reasons = new ArrayList<>();
        boolean unavailable;

        @Override
        public void deadLetter(SQSEvent.SQSMessage message, String reason) {
            if (unavailable) {
                throw new IllegalStateException("dead-letter queue unavailable");
            }
            messages.add(message);
            reasons.add(reason);
        }
    }

    /** Records the order of the calls and fails like the Neo4j adapter does. */
    private static final class RecordingRepository implements GraphRepository, Supplier<GraphRepository> {

        final List<String> calls = new ArrayList<>();
        boolean opened;
        boolean unreachable;
        AnalysisResult saved;

        @Override
        public GraphRepository get() {
            opened = true;
            return this;
        }

        @Override
        public void verifyConnectivity() {
            calls.add("verifyConnectivity");
            if (unreachable) {
                throw new ServiceUnavailableException("Connection refused: feeaba26.databases.neo4j.io:7687");
            }
        }

        @Override
        public void initSchema() {
            calls.add("initSchema");
        }

        @Override
        public void deleteAll() {
            calls.add("deleteAll");
        }

        @Override
        public void save(AnalysisResult result) {
            calls.add("save");
            saved = result;
        }

        @Override
        public void close() {
            calls.add("close");
        }
    }
}
