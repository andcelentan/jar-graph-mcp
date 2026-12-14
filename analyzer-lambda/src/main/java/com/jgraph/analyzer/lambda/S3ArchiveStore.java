package com.jgraph.analyzer.lambda;

import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.nio.file.Path;
import java.util.Map;

/**
 * Downloads uploads from S3 with the credentials and the region Lambda gives the function (its execution role and
 * {@code AWS_REGION}). One {@code GetObject} returns both the bytes and the user metadata.
 */
final class S3ArchiveStore implements ArchiveStore {

    private final S3Client s3;

    S3ArchiveStore(S3Client s3) {
        this.s3 = s3;
    }

    static S3ArchiveStore fromEnvironment() {
        return new S3ArchiveStore(S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build());
    }

    @Override
    public Map<String, String> download(UploadedArchive archive, Path target) {
        GetObjectRequest request = GetObjectRequest.builder().bucket(archive.bucket()).key(archive.key()).build();
        GetObjectResponse response = s3.getObject(request, ResponseTransformer.toFile(target));
        return response.metadata();
    }
}
