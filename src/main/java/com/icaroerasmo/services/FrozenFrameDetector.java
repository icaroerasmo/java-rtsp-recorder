package com.icaroerasmo.services;

import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.PropertiesUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Detects a camera whose recorder connection went stale: the ffmpeg process keeps
 * opening segments and the done-segments list keeps getting rewritten, but every
 * picture it stores is a copy of the same frozen frame — so file/mtime based health
 * checks stay green forever while the recording is useless.
 * <p>
 * The verdict is taken from the segment that is being written right now: two frames
 * sampled {@value #FIRST_OFFSET_SECONDS}s and {@value #SECOND_OFFSET_SECONDS}s into the
 * file must hash differently. When both match, a short fresh connection to the camera
 * tells apart a stuck recorder stream (live source shows another picture) from a
 * genuinely static scene (same picture -> keep recording). The same verdict must repeat
 * in two consecutive checker cycles before the stream is restarted. Sampling the tail
 * of the file ({@code -sseof}) is deliberately not the primary signal: on a file still
 * being written the seek keeps landing on the same frame. The segment age comes from
 * the timestamp in its name, because the frozen file keeps being written and its mtime
 * never gets old.
 * <p>
 * Every external call is bounded by {@value #PROCESS_TIMEOUT_MS}ms and anything that
 * cannot be measured (missing file, unreadable segment, timeout, no MD5 on the output)
 * is reported as indeterminate — the camera is left alone instead of being restarted.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class FrozenFrameDetector {

    /** Upper bound for any external call, so a hung ffmpeg never stalls the checker. */
    static final long PROCESS_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15);

    /** Frames sampled this far apart inside the same segment file. */
    static final int FIRST_OFFSET_SECONDS = 30;
    static final int SECOND_OFFSET_SECONDS = 90;

    /** The segment must already hold data for the second offset plus some margin. */
    static final long MIN_SEGMENT_AGE_MS = TimeUnit.SECONDS.toMillis(SECOND_OFFSET_SECONDS + 30);

    /** Empty or truncated files would make both samples match for the wrong reason. */
    static final long MIN_SEGMENT_BYTES = 64 * 1024;

    /** Same convention used by FfmpegUtil: <cameraName>YYYY-MM-DD_HH-MM-SS.mkv */
    private static final Pattern SEGMENT_NAME_PATTERN = Pattern.compile(
            "(.+)(\\d{4})-(\\d{2})-(\\d{2})_(\\d{2})-(\\d{2})-(\\d{2})\\.mkv");
    private static final DateTimeFormatter SEGMENT_TIME_FORMAT = DateTimeFormatter.ofPattern(
            "yyyy-MM-dd_HH-mm-ss");

    /**
     * A stuck stream repeats the same frame for hours, so waiting one more checker
     * cycle is cheap and avoids restarting a healthy camera exactly when a genuinely
     * still scene starts to move.
     */
    private static final int CONSECUTIVE_CANDIDATES_REQUIRED = 2;

    private final JavaRtspProperties javaRtspProperties;
    private final PropertiesUtil propertiesUtil;
    private final ProcessRunner processRunner;

    /** camName -> "segmentFileName|frozenMd5" seen in the previous cycle. */
    private final ConcurrentHashMap<String, String> pendingCandidates = new ConcurrentHashMap<>();

    /**
     * @return {@code true} only when the recorded frames are frozen while the live
     * source still produces new pictures, i.e. the recorder connection must be
     * restarted. {@code false} covers healthy streams, static scenes and any check
     * that could not be completed.
     */
    public boolean isStreamFrozen(String camName) {
        try {
            return check(camName);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pendingCandidates.remove(camName);
            log.debug("Cam {}: frozen frame check interrupted.", camName);
            return false;
        } catch (Exception e) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: frozen frame check is indeterminate: {}", camName, e.toString());
            return false;
        }
    }

    private boolean check(String camName) throws IOException, InterruptedException {

        final RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();
        final StorageProperties storageProperties = javaRtspProperties.getStorageProperties();

        final RtspProperties.Camera camera = rtspProperties.getCameras().stream().
                filter(candidate -> camName.equals(candidate.getName())).
                findFirst().
                orElse(null);

        if (camera == null || !camera.isEnabled()) {
            pendingCandidates.remove(camName);
            return false;
        }

        final Path segment = latestSegment(storageProperties.getTmpFolder(), camName);
        if (segment == null) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: no segment found to sample for frozen frames.", camName);
            return false;
        }

        if (!hasEnoughData(camName, segment)) {
            pendingCandidates.remove(camName);
            return false;
        }

        final String firstFrame = hashAt(segment, FIRST_OFFSET_SECONDS);
        final String secondFrame = hashAt(segment, SECOND_OFFSET_SECONDS);

        if (firstFrame == null || secondFrame == null) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: could not sample two frames of {} (indeterminate), skipping frozen check.",
                    camName, segment.getFileName());
            return false;
        }

        if (!firstFrame.equals(secondFrame)) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: frames {}s apart inside {} are different — stream is producing new pictures.",
                    camName, SECOND_OFFSET_SECONDS - FIRST_OFFSET_SECONDS, segment.getFileName());
            return false;
        }

        // Same picture a minute apart: either the recorder connection is stuck
        // repeating it or the scene is genuinely still. A short fresh connection
        // to the camera is what tells those two cases apart.
        final String sourceFrame = hashFromSource(camera);
        if (sourceFrame == null) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: could not sample the live source (indeterminate), skipping frozen check.", camName);
            return false;
        }

        if (sourceFrame.equals(firstFrame)) {
            pendingCandidates.remove(camName);
            log.debug("Cam {}: repeated frames match the live source — scene is static, keeping the stream.", camName);
            return false;
        }

        // Require the same verdict in two consecutive checker cycles: a scene that
        // was still and just started moving can otherwise look frozen for one cycle.
        final String candidate = segment.getFileName() + "|" + firstFrame;
        final String previous = pendingCandidates.put(camName, candidate);

        if (!candidate.equals(previous)) {
            log.warn("Cam {}: {} repeats frame md5 {} while the live source shows {}. Waiting for a second cycle before restarting.",
                    camName, segment.getFileName(), firstFrame, sourceFrame);
            return false;
        }

        pendingCandidates.remove(camName);
        log.warn("Cam {}: {} repeats the same frame (md5 {}) while the live source shows another one (md5 {}). Recorder connection is stuck.",
                camName, segment.getFileName(), firstFrame, sourceFrame);
        return true;
    }

    private boolean hasEnoughData(String camName, Path segment) {
        final File file = segment.toFile();
        // The frozen file keeps growing and its mtime keeps moving, so the age must
        // come from the timestamp in the name (segment start), not from lastModified.
        final long segmentStartMs = segmentStartMs(segment);
        final long ageMs = segmentStartMs < 0
                ? System.currentTimeMillis() - file.lastModified()
                : System.currentTimeMillis() - segmentStartMs;

        if (ageMs < MIN_SEGMENT_AGE_MS) {
            log.debug("Cam {}: segment {} is only {}ms old (< {}ms), not enough data to sample yet — skipping.",
                    camName, file.getName(), ageMs, MIN_SEGMENT_AGE_MS);
            return false;
        }

        if (file.length() < MIN_SEGMENT_BYTES) {
            log.debug("Cam {}: segment {} has only {} bytes (< {}), not enough data to sample — skipping.",
                    camName, file.getName(), file.length(), MIN_SEGMENT_BYTES);
            return false;
        }

        return true;
    }

    private Path latestSegment(String tmpFolder, String camName) {
        final Path folder = Path.of(tmpFolder);

        if (!Files.isDirectory(folder)) {
            return null;
        }

        try (Stream<Path> files = Files.list(folder)) {
            return files.
                    filter(Files::isRegularFile).
                    filter(path -> isSegmentOf(path, camName)).
                    max(Comparator.comparingLong(path -> path.toFile().lastModified())).
                    orElse(null);
        } catch (IOException e) {
            log.debug("Cam {}: could not list {}: {}", camName, tmpFolder, e.toString());
            return null;
        }
    }

    private boolean isSegmentOf(Path path, String camName) {
        final String fileName = path.getFileName().toString();
        final Matcher matcher = SEGMENT_NAME_PATTERN.matcher(fileName);
        return matcher.matches() && camName.equals(matcher.group(1));
    }

    /** Segment start instant read from the file name, or -1 when it cannot be parsed. */
    private long segmentStartMs(Path segment) {
        final Matcher matcher = SEGMENT_NAME_PATTERN.matcher(segment.getFileName().toString());

        if (!matcher.matches()) {
            return -1;
        }

        try {
            return LocalDateTime.parse(
                    matcher.group(2) + "-" + matcher.group(3) + "-" + matcher.group(4) + "_"
                            + matcher.group(5) + "-" + matcher.group(6) + "-" + matcher.group(7),
                    SEGMENT_TIME_FORMAT).
                    atZone(ZoneId.systemDefault()).
                    toInstant().
                    toEpochMilli();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private String hashAt(Path segment, int offsetSeconds) throws IOException, InterruptedException {
        final String binaryPath = javaRtspProperties.getRtspProperties().getBinaryPath();

        final List<String> command = List.of(
                binaryPath,
                "-nostdin",
                "-v", "error",
                "-ss", String.valueOf(offsetSeconds),
                "-i", segment.toString(),
                "-frames:v", "1",
                "-f", "md5", "-");

        return md5From(processRunner.run(command, PROCESS_TIMEOUT_MS));
    }

    private String hashFromSource(RtspProperties.Camera camera) throws IOException, InterruptedException {
        final String binaryPath = javaRtspProperties.getRtspProperties().getBinaryPath();

        final List<String> command = List.of(
                binaryPath,
                "-nostdin",
                "-v", "error",
                "-rtsp_transport", "tcp",
                "-i", propertiesUtil.cameraUrlParser(camera),
                "-t", "3",
                "-frames:v", "1",
                "-f", "md5", "-");

        return md5From(processRunner.run(command, PROCESS_TIMEOUT_MS));
    }

    private String md5From(String output) {
        if (output == null || output.isBlank()) {
            return null;
        }

        for (String line : output.split("\\R")) {
            final String trimmed = line.trim();
            if (trimmed.startsWith("MD5=")) {
                final String hash = trimmed.substring("MD5=".length()).trim();
                return hash.isEmpty() ? null : hash;
            }
        }

        return null;
    }
}
