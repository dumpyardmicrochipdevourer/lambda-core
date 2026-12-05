package com.microchip.lambda_core.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

class ShareObjectsTest {

    @Test
    void streamsMultipartReadsOnlyTheRequestedRangeAndCleansUp() throws IOException {
        var fixture = new Bucket();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/swap", fixture::request);
        server.start();
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("example", "example")))
                .forcePathStyle(true)
                .serviceConfiguration(c -> c.chunkedEncodingEnabled(false))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build()) {
            ShareObjects objects = new ShareObjects("swap", s3);
            UUID share = UUID.randomUUID();
            UUID file = UUID.randomUUID();
            byte[] data = new byte[8 * 1024 * 1024 + 3];
            data[data.length - 2] = 9;
            data[data.length - 1] = 7;

            assertEquals(data.length, objects.write(share, file, new ByteArrayInputStream(data),
                    data.length, Instant.now().plusSeconds(30)));
            assertEquals(2, fixture.parts);
            assertArrayEquals(data, fixture.bytes.toByteArray());
            try (var stream = objects.open(share, file, "bytes=" + (data.length - 2) + "-" + (data.length - 1))) {
                assertArrayEquals(new byte[] {9, 7}, stream.readAllBytes());
            }
            objects.delete(share, file);
            assertEquals(1, fixture.aborted);
            assertEquals(0, fixture.bytes.size());
        } finally {
            server.stop(0);
        }
    }

    private static class Bucket {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int parts;
        int aborted;
        String key;

        void request(HttpExchange request) throws IOException {
            try (request) {
                String query = request.getRequestURI().getQuery();
                switch (request.getRequestMethod()) {
                    case "POST" -> xml(request, query.startsWith("uploads")
                            ? "<InitiateMultipartUploadResult><UploadId>upload</UploadId></InitiateMultipartUploadResult>"
                            : "<CompleteMultipartUploadResult><ETag>done</ETag></CompleteMultipartUploadResult>");
                    case "PUT" -> {
                        key = request.getRequestURI().getPath().substring("/swap/".length());
                        request.getRequestBody().transferTo(bytes);
                        request.getResponseHeaders().set("ETag", "\"part-" + ++parts + "\"");
                        request.sendResponseHeaders(200, -1);
                    }
                    case "GET" -> {
                        if (query != null && query.contains("uploads")) {
                            xml(request, "<ListMultipartUploadsResult><IsTruncated>false</IsTruncated>"
                                    + "<Upload><Key>" + key + "</Key><UploadId>pending</UploadId></Upload>"
                                    + "</ListMultipartUploadsResult>");
                            return;
                        }
                        byte[] file = bytes.toByteArray();
                        String range = request.getRequestHeaders().getFirst("Range");
                        if (!("bytes=" + (file.length - 2) + "-" + (file.length - 1)).equals(range)) {
                            request.sendResponseHeaders(416, -1);
                            return;
                        }
                        request.getResponseHeaders().set("Content-Range",
                                "bytes " + (file.length - 2) + "-" + (file.length - 1) + "/" + file.length);
                        request.sendResponseHeaders(206, 2);
                        request.getResponseBody().write(file, file.length - 2, 2);
                    }
                    case "DELETE" -> {
                        if ("uploadId=pending".equals(query)) {
                            aborted++;
                        } else {
                            bytes.reset();
                        }
                        request.sendResponseHeaders(204, -1);
                    }
                    default -> request.sendResponseHeaders(405, -1);
                }
            }
        }

        private static void xml(HttpExchange request, String xml) throws IOException {
            byte[] body = xml.getBytes(StandardCharsets.UTF_8);
            request.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
            request.getResponseHeaders().set("Content-Type", "application/xml");
            request.sendResponseHeaders(200, body.length);
            request.getResponseBody().write(body);
        }
    }
}
