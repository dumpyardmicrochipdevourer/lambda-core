package com.microchip.lambda_core.storage;

import com.microchip.lambda_core.domain.FileStatus;
import com.microchip.lambda_core.domain.ShareFile;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.beans.factory.annotation.Autowired;
import software.amazon.awssdk.core.exception.SdkException;
import org.springframework.stereotype.Component;

@Component
public class ShareStorage {

    private static final int BUFFER_SIZE = 8192;

    // the free-space floor is rechecked this often while a body streams in
    private static final long DISK_CHECK_EVERY = 4L * 1024 * 1024;

    private final Path root;
    private final StorageBudget budget;
    private final Optional<ShareObjects> objects;

    private final Counter uploaded;

    public ShareStorage(StorageProperties properties, StorageBudget budget, MeterRegistry registry) {
        this(properties, budget, registry, Optional.empty());
    }

    @Autowired
    ShareStorage(StorageProperties properties, StorageBudget budget, MeterRegistry registry,
            Optional<ShareObjects> objects) {
        this.root = Path.of(properties.root()).resolve("share");
        this.budget = budget;
        this.objects = objects;
        this.uploaded = Counter.builder("lambda.uploaded").baseUnit("bytes").tag("kind", "share").register(registry);
    }

    public long write(UUID shareId, UUID fileId, InputStream body, long limit, Instant deadline) throws IOException {
        if (objects.isPresent()) {
            long written = objects.get().write(shareId, fileId, body, limit, deadline);
            uploaded.increment(written);
            return written;
        }
        Path target = locate(shareId, fileId);
        Files.createDirectories(target.getParent());
        long total = 0;
        try (OutputStream out = Files.newOutputStream(
                target, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = body.read(buffer)) != -1) {
                if (!deadline.isAfter(Instant.now())) {
                    throw new InterruptedIOException("время загрузки истекло");
                }
                if (read > limit - total) {
                    throw new FileTooLargeException(limit);
                }
                total += read;
                if (total / DISK_CHECK_EVERY != (total - read) / DISK_CHECK_EVERY) {
                    budget.requireDiskRoom(0);
                }
                out.write(buffer, 0, read);
                uploaded.increment(read);
            }
            if (!deadline.isAfter(Instant.now())) {
                throw new InterruptedIOException("время загрузки истекло");
            }
            return total;
        }
    }

    public void deleteFile(UUID shareId, UUID fileId) throws IOException {
        Files.deleteIfExists(locate(shareId, fileId));
        if (objects.isPresent()) {
            try {
                objects.get().delete(shareId, fileId);
            } catch (SdkException e) {
                throw new IOException("не удалось удалить файл из S3", e);
            }
        }
    }

    public Path locate(UUID shareId, UUID fileId) {
        return root.resolve(shareId.toString()).resolve(fileId.toString());
    }

    public void copy(UUID shareId, UUID fileId, long start, long length, OutputStream out) throws IOException {
        if (length == 0) {
            return;
        }
        Path local = locate(shareId, fileId);
        if (objects.isPresent() && !Files.exists(local)) {
            String range = "bytes=" + start + "-" + (start + length - 1);
            try (InputStream in = objects.get().open(shareId, fileId, range)) {
                in.transferTo(out);
            } catch (SdkException e) {
                throw new IOException("не удалось скачать файл из S3", e);
            }
        } else {
            try (InputStream in = Files.newInputStream(local)) {
                in.skipNBytes(start);
                byte[] buffer = new byte[BUFFER_SIZE];
                for (long remaining = length; remaining > 0;) {
                    int count = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (count < 0) {
                        throw new IOException("файл короче ожидаемого");
                    }
                    out.write(buffer, 0, count);
                    remaining -= count;
                }
            }
        }
    }

    public void writeArchive(UUID shareId, List<ShareFile> files, OutputStream out) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(Deflater.NO_COMPRESSION);
            for (ShareFile file : files) {
                if (file.getStatus() != FileStatus.COMPLETE) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(file.getName()));
                copy(shareId, file.getId(), 0, file.getSizeBytes(), zip);
                zip.closeEntry();
            }
        }
    }

    public void deleteShareDir(UUID shareId) throws IOException {
        Path dir = root.resolve(shareId.toString());
        if (Files.exists(dir)) {
            try (var paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
        if (objects.isPresent()) {
            try {
                objects.get().deleteShare(shareId);
            } catch (SdkException e) {
                throw new IOException("не удалось удалить обмен из S3", e);
            }
        }
        budget.forgetShare(shareId);
    }
}
