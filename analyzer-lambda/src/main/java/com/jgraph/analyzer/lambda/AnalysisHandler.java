package com.jgraph.analyzer.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jgraph.analyzer.Analysis;
import com.jgraph.analyzer.config.AnalysisConfig;
import com.jgraph.analyzer.config.DatabaseConfig;
import com.jgraph.analyzer.repository.GraphRepository;
import com.jgraph.analyzer.repository.Neo4jGraphRepository;
import com.jgraph.analyzer.source.PackageFilter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The analyzer on AWS Lambda (ADR-0014): S3 sends "Object Created" events to EventBridge, EventBridge puts them in an
 * SQS FIFO queue with one message group, and this function consumes the queue one message at a time, so analyses,
 * which replace the whole graph, never overlap.
 * <p>
 * Every failure is thrown: Lambda then returns the message to the queue, and after its last attempt SQS moves it to
 * the dead-letter queue. Problems with the upload itself ({@link AnalysisRejectedException}) are found before the
 * database is touched; the package filter (ADR-0012) comes from the object metadata {@code include}, set at upload with
 * {@code aws s3 cp app.jar s3://bucket/ --metadata include=com.acme}, or else from {@code ANALYZER_INCLUDE}.
 */
public final class AnalysisHandler implements RequestHandler<SQSEvent, Void> {

    /** User metadata key, {@code x-amz-meta-include} on the wire. */
    static final String INCLUDE_METADATA = "include";

    private final ObjectMapper json = new ObjectMapper();
    private final ArchiveStore archives;
    private final Supplier<GraphRepository> repositories;
    private final Supplier<Optional<String>> defaultInclude;
    private final Path workDirectory;

    /** The constructor Lambda calls, once per execution environment. */
    public AnalysisHandler() {
        this(S3ArchiveStore.fromEnvironment(),
                () -> new Neo4jGraphRepository(DatabaseConfig.load()),
                () -> AnalysisConfig.load().include(),
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    AnalysisHandler(ArchiveStore archives, Supplier<GraphRepository> repositories,
                    Supplier<Optional<String>> defaultInclude, Path workDirectory) {
        this.archives = archives;
        this.repositories = repositories;
        this.defaultInclude = defaultInclude;
        this.workDirectory = workDirectory;
    }

    @Override
    public Void handleRequest(SQSEvent event, Context context) {
        // The event source mapping sends one message at a time (batch size 1); a loop keeps a larger batch correct
        for (SQSEvent.SQSMessage message : event.getRecords()) {
            analyze(UploadedArchive.fromEventBridgeEvent(message.getBody(), json));
        }
        return null;
    }

    private void analyze(UploadedArchive upload) {
        System.out.println("Upload received: " + upload);
        if (!upload.isArchive()) {
            throw new AnalysisRejectedException("Not a .jar, .war or .ear: " + upload);
        }
        // /tmp outlives the invocation in a warm execution environment: a unique name, deleted at the end
        Path archive = workDirectory.resolve(UUID.randomUUID() + "-" + upload.fileName());
        try {
            Map<String, String> metadata = archives.download(upload, archive);
            PackageFilter filter = packageFilter(upload, metadata);
            try (GraphRepository repository = repositories.get()) {
                // Fail fast, as the command line does: reading a large archive takes long
                repository.verifyConnectivity();
                if (Analysis.run(archive, filter, repository) == Analysis.Outcome.NO_MATCHING_CLASS) {
                    throw new AnalysisRejectedException("No class of " + upload + " matches " + filter
                            + ": the graph is left as it is");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + upload, e);
        } finally {
            deleteQuietly(archive);
        }
    }

    private PackageFilter packageFilter(UploadedArchive upload, Map<String, String> metadata) {
        Optional<String> include = Optional.ofNullable(metadata.get(INCLUDE_METADATA))
                .filter(value -> !value.isBlank())
                .or(defaultInclude);
        if (include.isEmpty()) {
            throw new AnalysisRejectedException("Choose the packages to analyze for " + upload + ": upload it with "
                    + "--metadata include=com.acme.* (or include=* for every class), or set ANALYZER_INCLUDE");
        }
        try {
            return PackageFilter.parse(include.get());
        } catch (IllegalArgumentException e) {
            throw new AnalysisRejectedException("Invalid package filter for " + upload + ": " + e.getMessage());
        }
    }

    private static void deleteQuietly(Path archive) {
        try {
            Files.deleteIfExists(archive);
        } catch (IOException e) {
            System.err.println("Cannot delete " + archive + ": " + e.getMessage());
        }
    }
}
