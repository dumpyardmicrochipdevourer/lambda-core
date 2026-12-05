package com.microchip.lambda_core.service;

import com.microchip.lambda_core.domain.FileStatus;
import com.microchip.lambda_core.domain.Share;
import com.microchip.lambda_core.domain.ShareFile;
import com.microchip.lambda_core.domain.dto.ShareFileResource;
import com.microchip.lambda_core.domain.repo.ShareFileRepository;
import com.microchip.lambda_core.domain.repo.ShareRepository;
import com.microchip.lambda_core.service.exceptions.ShareFileNotFoundException;
import com.microchip.lambda_core.service.exceptions.ShareNotFoundException;
import com.microchip.lambda_core.service.util.FileNames;
import com.microchip.lambda_core.service.util.ShareCodeGenerator;
import com.microchip.lambda_core.storage.FileTooLargeException;
import com.microchip.lambda_core.storage.ShareStorage;
import com.microchip.lambda_core.storage.StorageBudget;
import com.microchip.lambda_core.storage.StorageProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class ShareService {

    private static final int CODE_ATTEMPTS = 10;
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(15);

    private final ShareRepository shareRepository;
    private final ShareFileRepository shareFileRepository;
    private final ShareStorage storage;
    private final ShareCodeGenerator codeGenerator;
    private final StorageBudget budget;
    private final long maxFileBytes;

    public ShareService(
            ShareRepository shareRepository,
            ShareFileRepository shareFileRepository,
            ShareStorage storage,
            ShareCodeGenerator codeGenerator,
            StorageBudget budget,
            StorageProperties properties) {
        this.shareRepository = shareRepository;
        this.shareFileRepository = shareFileRepository;
        this.storage = storage;
        this.codeGenerator = codeGenerator;
        this.budget = budget;
        this.maxFileBytes = properties.maxFileBytes();
    }

    public Share createCode(Duration ttl) {
        for (int attempt = 0; attempt < CODE_ATTEMPTS; attempt++) {
            Share share = new Share(codeGenerator.generate(), Instant.now().plus(ttl));
            try {
                return shareRepository.saveAndFlush(share);
            } catch (DataIntegrityViolationException e) {
            }
        }
        throw new IllegalStateException("не удалось подобрать свободный код обмена");
    }

    public ShareFile uploadFile(String code, String name, String contentType, String client,
            long contentLength, InputStream body) throws IOException {
        String clean = FileNames.validate(name);
        Share share = liveShare(code);
        if (contentLength > maxFileBytes) {
            throw new FileTooLargeException(maxFileBytes);
        }
        long reservation = contentLength >= 0 ? contentLength : Math.min(maxFileBytes, budget.shareLimit());
        UUID shareId = share.getId();
        budget.reserveShare(shareId, code, share.getExpiresAt(), client, reservation);
        long stored = 0;
        ShareFile file = null;
        try {
            file = shareFileRepository.saveAndFlush(new ShareFile(shareId, clean, 0, contentType));
            Instant deadline = Instant.now().plus(UPLOAD_TIMEOUT);
            if (share.getExpiresAt().isBefore(deadline)) {
                deadline = share.getExpiresAt();
            }
            long written = storage.write(shareId, file.getId(), body, reservation, deadline);
            if (contentLength >= 0 && written != contentLength) {
                throw new IllegalArgumentException("размер файла не совпадает с Content-Length");
            }
            file.markComplete(written);
            ShareFile saved = shareFileRepository.saveAndFlush(file);
            stored = written;
            return saved;
        } catch (IOException | RuntimeException e) {
            if (file != null) {
                // Keep the reservation until the expired exchange is cleaned if deleting the file fails.
                stored = reservation;
                try {
                    storage.deleteFile(shareId, file.getId());
                    stored = 0;
                    shareFileRepository.delete(file);
                } catch (IOException | RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        } finally {
            budget.finishShare(shareId, client, reservation, stored);
        }
    }

    public Share get(String code) {
        return liveShare(code);
    }

    public List<ShareFile> listFiles(String code) {
        Share share = liveShare(code);
        return shareFileRepository.findByShareId(share.getId()).stream()
                .filter(f -> f.getStatus() == FileStatus.COMPLETE)
                .toList();
    }

    public void writeArchive(Share share, OutputStream out) throws IOException {
        List<ShareFile> files = shareFileRepository.findByShareId(share.getId());
        storage.writeArchive(share.getId(), files, out);
    }

    public ShareFileResource getFile(String code, UUID fileId) {
        Share share = liveShare(code);
        ShareFile file = shareFileRepository.findById(fileId)
                .filter(f -> f.getShareId().equals(share.getId()))
                .filter(f -> f.getStatus() == FileStatus.COMPLETE)
                .orElseThrow(() -> new ShareFileNotFoundException(fileId));

        return new ShareFileResource(
                share.getId(), file.getId(),
                file.getName(),
                file.getContentType(),
                file.getSizeBytes());
    }

    public void copyFile(ShareFileResource file, long start, long length, OutputStream out) throws IOException {
        storage.copy(file.shareId(), file.fileId(), start, length, out);
    }

    private Share liveShare(String code) {
        return shareRepository.findByCode(code)
                .filter(s -> s.getExpiresAt().isAfter(Instant.now()))
                .orElseThrow(() -> new ShareNotFoundException(code));
    }
}
