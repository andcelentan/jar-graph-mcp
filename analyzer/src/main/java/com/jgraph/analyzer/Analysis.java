package com.jgraph.analyzer;

import com.jgraph.analyzer.model.AnalysisResult;
import com.jgraph.analyzer.model.JavaClass;
import com.jgraph.analyzer.model.JavaMethod;
import com.jgraph.analyzer.parser.BytecodeReader;
import com.jgraph.analyzer.parser.ReadResult;
import com.jgraph.analyzer.repository.GraphRepository;
import com.jgraph.analyzer.resolver.ModelResolver;
import com.jgraph.analyzer.source.ArchiveClassFileSource;
import com.jgraph.analyzer.source.PackageFilter;

import java.io.IOException;
import java.nio.file.Path;

/**
 * One analysis, whoever starts it (the command line, a Lambda function): read the archive, resolve the model, replace
 * the graph with it (ADR-0002). The caller has already checked its input and the connection to the database.
 */
public final class Analysis {

    public enum Outcome {
        /** The graph now holds this archive. */
        ANALYZED,
        /** No class of the archive matches the filter: the graph is left as it is. */
        NO_MATCHING_CLASS
    }

    private Analysis() {
    }

    /**
     * @throws IOException if the archive cannot be read
     * @throws org.neo4j.driver.exceptions.Neo4jException if writing fails, possibly leaving the graph incomplete
     */
    public static Outcome run(Path archive, PackageFilter filter, GraphRepository repository) throws IOException {
        System.out.println("Start analysis: " + archive.toAbsolutePath() + " (packages: " + filter + ")");
        long start = System.currentTimeMillis();

        ReadResult read = new BytecodeReader(filter).read(new ArchiveClassFileSource(archive));
        System.out.printf("Bytecode parsed: %d classes from %d class files (%d outside %s, %d duplicates skipped).%n",
                read.model().classes().size(), read.classFilesRead(), read.excludedByFilter(), filter,
                read.duplicatesSkipped());
        if (read.model().classes().isEmpty()) {
            // Persisting would wipe the graph and write nothing
            System.err.println("No class matches " + filter + ": nothing analyzed, the graph is left as it is.");
            return Outcome.NO_MATCHING_CLASS;
        }

        AnalysisResult result = new ModelResolver().resolve(read.model());

        System.out.println("Persisting the graph...");
        repository.initSchema();
        repository.deleteAll();
        repository.save(result);
        System.out.println("Persistence complete.");

        printSummary(result, System.currentTimeMillis() - start);
        return Outcome.ANALYZED;
    }

    private static void printSummary(AnalysisResult result, long elapsedMs) {
        long interfaceCount = result.classes().stream().filter(JavaClass::isInterface).count();
        long transactionalCount = result.methods().stream().filter(JavaMethod::isTransactional).count();

        System.out.println("========================================");
        System.out.printf("Execution time:        %d ms%n", elapsedMs);
        System.out.printf("Total classes:         %d (%d interfaces)%n", result.classes().size(), interfaceCount);
        System.out.printf("Total methods:         %d (%d @Transactional)%n", result.methods().size(), transactionalCount);
        System.out.printf("Invocations [:CALLS]:  %d%n", result.calls().size());
        System.out.printf("Overrides:             %d%n", result.overrides().size());
        System.out.println("========================================");
    }
}
