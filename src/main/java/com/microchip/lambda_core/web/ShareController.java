package com.microchip.lambda_core.web;

import com.microchip.lambda_core.domain.Share;
import com.microchip.lambda_core.domain.ShareFile;
import com.microchip.lambda_core.domain.dto.CreateShareRequest;
import com.microchip.lambda_core.domain.dto.ShareFileView;
import com.microchip.lambda_core.domain.dto.ShareFileResource;
import com.microchip.lambda_core.domain.dto.ShareManifestView;
import com.microchip.lambda_core.domain.dto.ShareView;
import com.microchip.lambda_core.service.ShareService;
import com.microchip.lambda_core.service.exceptions.ShareFileNotFoundException;
import com.microchip.lambda_core.service.exceptions.ShareNotFoundException;
import com.microchip.lambda_core.service.exceptions.TooManyRequestsException;
import com.microchip.lambda_core.storage.FileTooLargeException;
import com.microchip.lambda_core.storage.StorageFullException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api/share")
public class ShareController {

    private static final Set<Long> ALLOWED_TTL_SECONDS = Set.of(900L, 3600L, 86400L);

    private final ShareService shareService;
    private final ShareRateLimit rateLimit;

    public ShareController(ShareService shareService, ShareRateLimit rateLimit) {
        this.shareService = shareService;
        this.rateLimit = rateLimit;
    }

    @PostMapping
    public ShareView createCode(@RequestBody CreateShareRequest request, HttpServletRequest http) {
        if (!ALLOWED_TTL_SECONDS.contains(request.ttlSeconds())) {
            throw new IllegalArgumentException("ttlSeconds должен быть одним из " + ALLOWED_TTL_SECONDS);
        }
        rateLimit.create(sender(http));
        Share share = shareService.createCode(Duration.ofSeconds(request.ttlSeconds()));
        http.getSession();
        return new ShareView(share.getCode(), share.getExpiresAt());
    }

    @PutMapping("/{code}/files/{name}")
    @ResponseStatus(HttpStatus.CREATED)
    public ShareFileView upload(
            @PathVariable String code,
            @PathVariable String name,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            HttpServletRequest request) throws IOException {
        String address = sender(request);
        rateLimit.upload(address);
        HttpSession session = request.getSession(false);
        String client = session == null ? "ip:" + address : "session:" + session.getId();
        ShareFile file = shareService.uploadFile(
                code, name, contentType, client, request.getContentLengthLong(), request.getInputStream());
        return new ShareFileView(file.getId(), file.getName(), file.getSizeBytes());
    }

    // core is only reachable through the web gateway, which sets X-Real-IP
    private static String sender(HttpServletRequest request) {
        String real = request.getHeader("X-Real-IP");
        return real != null && !real.isBlank() ? real : request.getRemoteAddr();
    }

    @GetMapping("/{code}")
    public ShareManifestView manifest(@PathVariable String code) {
        Share share = shareService.get(code);
        List<ShareFileView> files = shareService.listFiles(code).stream()
                .map(f -> new ShareFileView(f.getId(), f.getName(), f.getSizeBytes()))
                .toList();
        return new ShareManifestView(share.getCode(), share.getExpiresAt(), files);
    }

    @GetMapping("/{code}/files/{fileId}")
    public ResponseEntity<StreamingResponseBody> download(
            @PathVariable String code,
            @PathVariable UUID fileId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        ShareFileResource file = shareService.getFile(code, fileId);
        long start = 0;
        long end = file.sizeBytes() - 1;
        var response = ResponseEntity.ok();
        if (rangeHeader != null) {
            try {
                var range = HttpRange.parseRanges(rangeHeader).getFirst();
                start = range.getRangeStart(file.sizeBytes());
                end = range.getRangeEnd(file.sizeBytes());
                if (start > end || start >= file.sizeBytes()) {
                    throw new IllegalArgumentException("invalid byte range");
                }
                response = ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + file.sizeBytes());
            } catch (IllegalArgumentException | java.util.NoSuchElementException e) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + file.sizeBytes()).build();
            }
        }
        long offset = start;
        long length = end - start + 1;
        String type = file.contentType() != null ? file.contentType() : MediaType.APPLICATION_OCTET_STREAM_VALUE;
        String disposition = ContentDisposition.attachment().filename(file.name(), StandardCharsets.UTF_8)
                .build().toString();
        return response
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_TYPE, type)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(length)
                .body(out -> shareService.copyFile(file, offset, length, out));
    }

    // (╥﹏╥) (╥﹏╥) (╥﹏╥) (╥﹏╥) (╥﹏╥)
    @GetMapping("/{code}/archive")
    public ResponseEntity<StreamingResponseBody> archive(@PathVariable String code) {
        // runs before the async body starts — headers are already committed by
        // then so a missing code needs to fail here to still come back as 404
        Share share = shareService.get(code);
        StreamingResponseBody body = out -> shareService.writeArchive(share, out);

        String disposition = ContentDisposition.attachment().filename(share.getCode() + ".zip", StandardCharsets.UTF_8)
                .build().toString();

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/zip")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .body(body);
    }

    @ExceptionHandler(ShareNotFoundException.class)
    ProblemDetail handleNotFound(ShareNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ShareFileNotFoundException.class)
    ProblemDetail handleFileNotFound(ShareFileNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail handleBadRequest(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handleDuplicate(DataIntegrityViolationException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "файл с таким именем уже есть");
    }

    @ExceptionHandler(StorageFullException.class)
    ProblemDetail handleFull(StorageFullException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.INSUFFICIENT_STORAGE, e.getMessage());
    }

    @ExceptionHandler(FileTooLargeException.class)
    ProblemDetail handleTooLarge(FileTooLargeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYLOAD_TOO_LARGE, e.getMessage());
    }

    @ExceptionHandler(TooManyRequestsException.class)
    ProblemDetail handleTooMany(TooManyRequestsException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }

    @ExceptionHandler(InterruptedIOException.class)
    ProblemDetail handleTimeout(InterruptedIOException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.REQUEST_TIMEOUT, "время загрузки истекло");
    }
}
