package com.microchip.lambda_core.storage;

import com.microchip.lambda_core.service.exceptions.ShareNotFoundException;
import com.microchip.lambda_core.service.exceptions.TooManyRequestsException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

// Two limits no upload may cross: the swap as a whole has a ceiling, and the disk
// keeps a floor of free space so the database and the neighbours never run dry.
@Component
public class StorageBudget {

    private final Path root;
    private final long shareLimit;
    private final long minFree;
    private final long exchangeLimit;
    private final boolean remote;
    private final Map<String, Long> exchangeBytes = new HashMap<>();
    private final Map<UUID, Integer> activeExchanges = new HashMap<>();
    private final Map<String, Integer> activeClients = new HashMap<>();
    private long shareUsed;
    private long reserved;
    private int activeUploads;

    public StorageBudget(StorageProperties properties) {
        this(properties, Optional.empty());
    }

    @Autowired
    StorageBudget(StorageProperties properties, Optional<ShareObjects> objects) {
        this.root = Path.of(properties.root());
        this.shareLimit = properties.shareTotalBytes();
        this.minFree = properties.minFreeBytes();
        this.exchangeLimit = properties.maxFileBytes();
        this.remote = objects.isPresent();
        try {
            Path shares = Files.createDirectories(root.resolve("share"));
            try (var entries = Files.list(shares)) {
                for (Path entry : entries.toList()) {
                    long bytes = sizeOf(entry);
                    if (bytes > 0) {
                        exchangeBytes.put(entry.getFileName().toString(), bytes);
                    }
                    shareUsed += bytes;
                }
            }
            objects.ifPresent(s3 -> s3.existingBytes().forEach((key, bytes) -> {
                exchangeBytes.merge(key, bytes, Long::sum);
                shareUsed += bytes;
            }));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized void reserveShare(UUID shareId, String code, Instant expiresAt, String client, long bytes) {
        if (!expiresAt.isAfter(Instant.now())) {
            throw new ShareNotFoundException(code);
        }
        if (activeUploads >= 8 || activeClients.getOrDefault(client, 0) >= 2) {
            throw new TooManyRequestsException();
        }
        String key = shareId.toString();
        if (bytes > exchangeLimit - exchangeBytes.getOrDefault(key, 0L)
                || bytes > shareLimit - shareUsed - reserved) {
            throw new StorageFullException();
        }
        requireDiskRoom(remote ? 0 : reserved + bytes);
        reserved += bytes;
        exchangeBytes.merge(key, bytes, Long::sum);
        activeUploads++;
        activeClients.merge(client, 1, Integer::sum);
        activeExchanges.merge(shareId, 1, Integer::sum);
    }

    public synchronized void finishShare(UUID shareId, String client, long reservation, long stored) {
        reserved -= reservation;
        shareUsed += stored;
        exchangeBytes.computeIfPresent(shareId.toString(), (key, bytes) -> {
            long remaining = bytes - reservation + stored;
            return remaining == 0 ? null : remaining;
        });
        activeUploads--;
        activeClients.computeIfPresent(client, (key, count) -> count == 1 ? null : count - 1);
        activeExchanges.computeIfPresent(shareId, (key, count) -> count == 1 ? null : count - 1);
    }

    public synchronized boolean hasActiveUpload(UUID shareId) {
        return activeExchanges.containsKey(shareId);
    }

    public synchronized void forgetShare(UUID shareId) {
        Long bytes = exchangeBytes.remove(shareId.toString());
        if (bytes != null) {
            shareUsed -= bytes;
        }
    }

    public void requireDiskRoom(long bytes) {
        if (diskFree() - bytes < minFree) {
            throw new StorageFullException();
        }
    }

    public synchronized long shareUsed() { return shareUsed; }
    public synchronized long shareReserved() { return reserved; }
    public long shareLimit() { return shareLimit; }
    public long minFree() { return minFree; }

    public long diskFree() {
        try {
            return Files.getFileStore(root).getUsableSpace();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static long sizeOf(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return 0;
        }
        try (var paths = Files.walk(dir)) {
            return paths.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        }
    }
}
