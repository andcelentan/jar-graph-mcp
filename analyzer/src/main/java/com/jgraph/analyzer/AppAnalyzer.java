package com.jgraph.analyzer;

import com.jgraph.analyzer.config.AnalysisConfig;
import com.jgraph.analyzer.config.DatabaseConfig;
import com.jgraph.analyzer.repository.GraphRepository;
import com.jgraph.analyzer.repository.Neo4jGraphRepository;
import com.jgraph.analyzer.source.PackageFilter;
import org.neo4j.driver.exceptions.Neo4jException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;

public class AppAnalyzer {

    /** Exit codes: a CI job or an ECS task must fail when the analysis does. */
    static final int OK = 0;
    static final int FAILED = 1;
    static final int INVALID_INPUT = 2;

    public static void main(String[] args) {
        int status = run(() -> new Neo4jGraphRepository(DatabaseConfig.load()), args);
        if (status != OK) {
            System.exit(status);
        }
    }

    /**
     * @param repositories opens the graph repository; called only once the input is valid, and it may throw
     *                     {@link IllegalArgumentException} for an invalid database configuration
     */
    static int run(Supplier<GraphRepository> repositories, String... args) {
        CommandLine commandLine;
        Optional<PackageFilter> filter;
        try {
            commandLine = CommandLine.parse(args);
            // The command line wins over the configuration (ADR-0012)
            filter = commandLine.include().or(() -> AnalysisConfig.load().include().map(PackageFilter::parse));
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(CommandLine.USAGE);
            return INVALID_INPUT;
        }
        if (filter.isEmpty()) {
            System.err.println("Choose the packages to analyze: --include com.acme.* (or ANALYZER_INCLUDE, or "
                    + "analyzer.include), or --include-all for every class, libraries included.");
            System.err.println(CommandLine.USAGE);
            return INVALID_INPUT;
        }
        Path archive = commandLine.archive();
        if (!Files.isRegularFile(archive)) {
            System.err.println("Archive not found: " + archive.toAbsolutePath());
            return INVALID_INPUT;
        }

        GraphRepository repository;
        try {
            repository = repositories.get();
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid Neo4j configuration: " + e.getMessage());
            return INVALID_INPUT;
        }
        try (repository) {
            // Fail fast: reading and resolving a large archive takes long, and the database is needed only at the end
            System.out.println("Checking the connection to Neo4j...");
            try {
                repository.verifyConnectivity();
            } catch (Neo4jException e) {
                System.err.println("Cannot connect to Neo4j: nothing analyzed, the graph is left as it is. Check "
                        + "NEO4J_URI, NEO4J_USERNAME and NEO4J_PASSWORD (locally: is the Docker container running?).");
                System.err.println("Details: " + e.getMessage());
                return FAILED;
            }
            return switch (Analysis.run(archive, filter.get(), repository)) {
                case ANALYZED -> OK;
                case NO_MATCHING_CLASS -> INVALID_INPUT;
            };
        } catch (IOException e) {
            System.err.println("I/O error during the analysis: " + e.getMessage());
            return FAILED;
        } catch (Neo4jException e) {
            System.err.println("Database error while writing the graph, which may be incomplete: " + e.getMessage());
            return FAILED;
        }
    }
}
