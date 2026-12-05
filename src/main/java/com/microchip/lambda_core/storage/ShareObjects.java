package com.microchip.lambda_core.storage;

import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;

@Component
@ConditionalOnProperty(name = "lambda.storage.s3.enabled", havingValue = "true")
class ShareObjects {

    private static final String PREFIX = "lambda/share/";
    private static final int PART_BYTES = 8 * 1024 * 1024;
    private final S3Client s3;
    private final String bucket;

    @Autowired
    ShareObjects(
            @Value("${lambda.storage.s3.endpoint}") URI endpoint,
            @Value("${lambda.storage.s3.region}") String region,
            @Value("${lambda.storage.s3.bucket}") String bucket) {
        this(bucket, S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.of(region))
                .forcePathStyle(true)
                .serviceConfiguration(c -> c.chunkedEncodingEnabled(false))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofMinutes(2)))
                .build());
    }

    ShareObjects(String bucket, S3Client client) {
        this.bucket = bucket;
        this.s3 = client;
    }

    Map<String, Long> existingBytes() {
        // A stopped process cannot complete an upload. This prefix is owned by one lambda-core.
        abortUploads(PREFIX);
        Map<String, Long> bytes = new HashMap<>();
        s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(PREFIX)).contents().forEach(object -> {
            String relative = object.key().substring(PREFIX.length());
            String share = relative.split("/", 2)[0];
            bytes.merge(share, object.size(), Long::sum);
        });
        return bytes;
    }

    long write(UUID shareId, UUID fileId, InputStream body, long limit, Instant deadline) throws IOException {
        String key = key(shareId, fileId);
        byte[] buffer = new byte[PART_BYTES];
        int read = readPart(body, buffer, limit, 0, deadline);
        if (read == 0) {
            s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.empty());
            return 0;
        }

        String uploadId = s3.createMultipartUpload(r -> r.bucket(bucket).key(key)).uploadId();
        var parts = new ArrayList<CompletedPart>();
        long total = 0;
        while (read > 0) {
            int part = parts.size() + 1;
            var request = RequestBody.fromInputStream(new ByteArrayInputStream(buffer, 0, read), read);
            String etag = s3.uploadPart(
                    r -> r.bucket(bucket).key(key).uploadId(uploadId).partNumber(part), request).eTag();
            parts.add(CompletedPart.builder().partNumber(part).eTag(etag).build());
            total += read;
            read = readPart(body, buffer, limit, total, deadline);
        }
        checkDeadline(deadline);
        s3.completeMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(uploadId)
                .multipartUpload(upload -> upload.parts(parts)));
        return total;
    }

    private static int readPart(InputStream body, byte[] buffer, long limit, long written, Instant deadline)
            throws IOException {
        int target = (int) Math.min(buffer.length, limit - written + 1);
        int total = 0;
        while (total < target) {
            checkDeadline(deadline);
            int read = body.read(buffer, total, target - total);
            if (read < 0) {
                break;
            }
            total += read;
            if (total > limit - written) {
                throw new FileTooLargeException(limit);
            }
        }
        checkDeadline(deadline);
        return total;
    }

    private static void checkDeadline(Instant deadline) throws InterruptedIOException {
        if (!deadline.isAfter(Instant.now())) {
            throw new InterruptedIOException("время загрузки истекло");
        }
    }

    InputStream open(UUID shareId, UUID fileId, String range) {
        return s3.getObject(r -> r.bucket(bucket).key(key(shareId, fileId)).range(range));
    }

    void delete(UUID shareId, UUID fileId) {
        String key = key(shareId, fileId);
        abortUploads(key);
        s3.deleteObject(r -> r.bucket(bucket).key(key));
    }

    void deleteShare(UUID shareId) {
        String prefix = PREFIX + shareId + "/";
        abortUploads(prefix);
        s3.listObjectsV2Paginator(r -> r.bucket(bucket).prefix(prefix)).contents()
                .forEach(object -> s3.deleteObject(r -> r.bucket(bucket).key(object.key())));
    }

    private void abortUploads(String prefix) {
        String keyMarker = null;
        String uploadMarker = null;
        boolean more;
        do {
            var page = s3.listMultipartUploads(ListMultipartUploadsRequest
                    .builder().bucket(bucket).prefix(prefix).keyMarker(keyMarker).uploadIdMarker(uploadMarker).build());
            page.uploads().forEach(upload -> s3.abortMultipartUpload(
                    r -> r.bucket(bucket).key(upload.key()).uploadId(upload.uploadId())));
            more = Boolean.TRUE.equals(page.isTruncated());
            keyMarker = page.nextKeyMarker();
            uploadMarker = page.nextUploadIdMarker();
        } while (more);
    }

    private static String key(UUID shareId, UUID fileId) {
        return PREFIX + shareId + "/" + fileId;
    }

    @PreDestroy
    void close() {
        s3.close();
    }
}
