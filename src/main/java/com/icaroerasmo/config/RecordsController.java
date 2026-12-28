package com.icaroerasmo.config;

import com.icaroerasmo.dto.VideoRecord;
import com.icaroerasmo.services.RecordsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Lists recorded video segments (local + Google Drive) and streams a single
 * segment for playback. Local files are served directly (with HTTP Range support
 * for seeking); remote files are streamed on the fly from Google Drive via
 * {@code rclone cat}.
 */
@RestController
@RequestMapping("/api/records")
@RequiredArgsConstructor
@Log4j2
public class RecordsController {

    private final RecordsService recordsService;

    @GetMapping
    public List<VideoRecord> list() {
        return recordsService.listAll();
    }

    @GetMapping("/{filename}/stream")
    public ResponseEntity<?> stream(@PathVariable String filename,
                                    @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        Optional<Path> local = recordsService.resolveLocalPath(filename);
        if (local.isPresent()) {
            try {
                return serveLocal(local.get(), rangeHeader);
            } catch (IOException e) {
                log.warn("Failed to serve local record {}: {}", filename, e.getMessage());
                return ResponseEntity.status(502).build();
            }
        }

        String drivePath = recordsService.resolveDrivePath(filename);
        if (drivePath == null) {
            return ResponseEntity.notFound().build();
        }
        return serveRemote(filename, drivePath, rangeHeader);
    }

    @GetMapping("/{filename}/thumbnail")
    public ResponseEntity<byte[]> thumbnail(@PathVariable String filename) {
        byte[] thumb = recordsService.getThumbnail(filename);
        if (thumb == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                .body(thumb);
    }

    private ResponseEntity<?> serveLocal(Path path, String rangeHeader) throws IOException {
        Resource resource = new FileSystemResource(path);
        MediaType mediaType = MediaTypeFactory.getMediaType(resource)
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
        long total = resource.contentLength();

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            List<HttpRange> ranges;
            ResourceRegion region;
            try {
                ranges = HttpRange.parseRanges(rangeHeader);
                region = ranges.isEmpty() ? null : ranges.get(0).toResourceRegion(resource);
            } catch (IllegalArgumentException e) {
                return rangeNotSatisfiable(total);
            }
            if (region != null) {
                long start = region.getPosition();
                long end = start + region.getCount() - 1;
                if (total == 0 || start < 0 || start >= total || end < start) {
                    return rangeNotSatisfiable(total);
                }
                byte[] slice = readRange(path, start, end);
                return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                        .contentType(mediaType)
                        .contentLength(end - start + 1)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total)
                        .body(slice);
            }
        }

        return ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(total)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .body(resource);
    }

    private ResponseEntity<?> serveRemote(String filename, String drivePath, String rangeHeader) {
        byte[] bytes;
        try {
            bytes = recordsService.readDriveFile(drivePath);
        } catch (Exception e) {
            log.warn("Failed to stream Drive record {}: {}", filename, e.getMessage());
            return ResponseEntity.status(502).build();
        }

        MediaType mediaType = MediaTypeFactory.getMediaType(filename)
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
        long total = bytes.length;

        if (rangeHeader != null && !rangeHeader.isBlank()) {
            List<HttpRange> ranges;
            try {
                ranges = HttpRange.parseRanges(rangeHeader);
            } catch (IllegalArgumentException e) {
                return rangeNotSatisfiable(total);
            }
            if (!ranges.isEmpty()) {
                HttpRange range = ranges.get(0);
                long start = range.getRangeStart(total);
                long end = range.getRangeEnd(total);
                if (total == 0 || start < 0 || start >= total || end < start) {
                    return rangeNotSatisfiable(total);
                }
                byte[] slice = Arrays.copyOfRange(bytes, (int) start, (int) end + 1);
                return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                        .contentType(mediaType)
                        .contentLength(end - start + 1)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total)
                        .body(slice);
            }
        }

        return ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(total)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .body(bytes);
    }

    private byte[] readRange(Path path, long start, long end) throws IOException {
        try (InputStream in = Files.newInputStream(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            StreamUtils.copyRange(in, out, start, end);
            return out.toByteArray();
        }
    }

    private ResponseEntity<Void> rangeNotSatisfiable(long total) {
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + total)
                .build();
    }
}
