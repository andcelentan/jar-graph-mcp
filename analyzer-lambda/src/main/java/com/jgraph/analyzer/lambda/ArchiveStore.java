package com.jgraph.analyzer.lambda;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/** Where uploaded archives are kept: S3 in AWS, a fake in tests. */
interface ArchiveStore {

    /**
     * Copies the archive to {@code target}, a file that must not exist yet.
     *
     * @return the user metadata of the object, keys in lower case without the {@code x-amz-meta-} prefix
     */
    Map<String, String> download(UploadedArchive archive, Path target) throws IOException;
}
