package com.microchip.lambda_core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.microchip.lambda_core.service.exceptions.TooManyRequestsException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShareStorageTest {

    @TempDir Path root;

    @Test
    void swapAsAWholeHasACeilingAndGivesSpaceBack() throws IOException {
        StorageBudget budget = budget(1000, 0);
        ShareStorage storage = new ShareStorage(properties(1000, 0), budget, new SimpleMeterRegistry());
        UUID first = UUID.randomUUID();

        write(budget, storage, first, UUID.randomUUID(), 600);
        assertEquals(600, budget.shareUsed());

        UUID second = UUID.randomUUID();
        UUID file = UUID.randomUUID();
        assertThrows(StorageFullException.class, () -> write(budget, storage, second, file, 500));
        assertEquals(600, budget.shareUsed());
        assertEquals(false, Files.exists(storage.locate(second, file)));

        storage.deleteShareDir(first);
        assertEquals(0, budget.shareUsed());
        write(budget, storage, second, file, 500);
    }

    @Test
    void usageIsCountedFromDiskOnStart() throws IOException {
        StorageBudget budget = budget(1000, 0);
        ShareStorage storage = new ShareStorage(properties(1000, 0), budget, new SimpleMeterRegistry());
        write(budget, storage, UUID.randomUUID(), UUID.randomUUID(), 300);

        assertEquals(300, budget(1000, 0).shareUsed());
    }

    @Test
    void oldLocalFileCanStillBeReadByByteRange() throws IOException {
        StorageBudget budget = budget(1000, 0);
        ShareStorage storage = new ShareStorage(properties(1000, 0), budget, new SimpleMeterRegistry());
        UUID share = UUID.randomUUID();
        UUID file = UUID.randomUUID();
        Files.createDirectories(storage.locate(share, file).getParent());
        Files.write(storage.locate(share, file), new byte[] {1, 2, 3, 4});

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        storage.copy(share, file, 1, 2, out);

        assertArrayEquals(new byte[] {2, 3}, out.toByteArray());
    }

    @Test
    void nothingIsAcceptedBelowTheFreeSpaceFloor() {
        StorageBudget budget = budget(1000, Long.MAX_VALUE);

        assertThrows(StorageFullException.class,
                () -> budget.reserveShare(UUID.randomUUID(), "CODE", Instant.now().plusSeconds(60), "client", 1));
        assertThrows(StorageFullException.class, () -> budget.requireDiskRoom(0));
    }

    @Test
    void inFlightBytesCountAgainstTheExchangeAndGlobalBudget() {
        StorageBudget budget = new StorageBudget(new StorageProperties(root.toString(), 700, 1000, 0));
        UUID share = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(60);

        budget.reserveShare(share, "FIRST", expires, "client", 600);
        assertThrows(StorageFullException.class, () -> budget.reserveShare(share, "FIRST", expires, "other", 101));
        assertThrows(StorageFullException.class, () -> budget.reserveShare(other, "SECOND", expires, "other", 401));
        budget.finishShare(share, "client", 600, 0);
        budget.reserveShare(other, "SECOND", expires, "other", 700);
        assertEquals(700, budget.shareReserved());
    }

    @Test
    void uploadSlotsAreSharedAndReturned() {
        StorageBudget budget = budget(1000, 0);
        UUID share = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(60);
        for (int i = 0; i < 8; i++) {
            budget.reserveShare(share, "CODE", expires, "client" + i / 2, 1);
        }
        assertThrows(TooManyRequestsException.class,
                () -> budget.reserveShare(share, "CODE", expires, "another", 1));
        budget.finishShare(share, "client0", 1, 0);
        assertThrows(TooManyRequestsException.class,
                () -> budget.reserveShare(share, "CODE", expires, "client1", 1));
        budget.reserveShare(share, "CODE", expires, "client0", 1);
    }

    private static void write(StorageBudget budget, ShareStorage storage, UUID share, UUID file, int size)
            throws IOException {
        Instant expires = Instant.now().plusSeconds(60);
        budget.reserveShare(share, "CODE", expires, "client", size);
        long stored = 0;
        try {
            stored = storage.write(share, file, body(size), size, expires);
        } finally {
            budget.finishShare(share, "client", size, stored);
        }
    }

    private StorageBudget budget(long shareTotal, long minFree) {
        return new StorageBudget(properties(shareTotal, minFree));
    }

    private StorageProperties properties(long shareTotal, long minFree) {
        return new StorageProperties(root.toString(), 10_000, shareTotal, minFree);
    }

    private static ByteArrayInputStream body(int size) {
        return new ByteArrayInputStream(new byte[size]);
    }
}
