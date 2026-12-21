package com.icaroerasmo.services;

import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RcloneProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.PropertiesUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Frozen frame detection without ffmpeg: the {@link ProcessRunner} is scripted, so
 * every branch (frozen stream, static scene with encoder noise, young/missing
 * segment, failures) is exercised deterministically.
 */
class FrozenFrameDetectorTest {

    private static final String CAM = "garagem2";
    private static final String SEGMENT_NAME = CAM + "2026-12-21_10-00-00.mkv";
    private static final String OTHER_SEGMENT_NAME = "garagem12026-12-21_11-00-00.mkv";
    private static final String CAMERA_URL = "rtsp://admin:secret@192.168.1.16:554/onvif1";

    private static final String FROZEN_HASH = "11111111111111111111111111111111";
    private static final String OTHER_HASH = "22222222222222222222222222222222";

    /** Recorded frame and live source look nothing alike: connection is stuck. */
    private static final double STUCK_STREAM_PSNR = 5.0;

    /** Still scene: only compression noise separates the two samples. */
    private static final double STATIC_SCENE_PSNR = 45.0;

    private static final long OLD_ENOUGH_MS = 3 * 60_000L;
    private static final long FRESH_MS = 30_000L;
    private static final long ENOUGH_BYTES = 128 * 1024L;

    /** Commands spent per checker cycle once the segment repeats a frame. */
    private static final int COMMANDS_PER_CYCLE = 5;

    @TempDir
    Path tempDir;

    @Test
    void lowPsnrAgainstTheLiveSourceIsReportedAfterTwoCycles() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);
        var temporaryFramesBefore = temporaryFrames();

        assertFalse(detector.isStreamFrozen(CAM));
        assertTrue(detector.isStreamFrozen(CAM));

        assertEquals(2 * COMMANDS_PER_CYCLE, runner.commands.size());

        // Both samples come from the segment being written, 60s apart.
        assertTrue(runner.commands.get(0).contains("-ss 30"));
        assertTrue(runner.commands.get(0).contains(SEGMENT_NAME));
        assertTrue(runner.commands.get(1).contains("-ss 90"));
        assertTrue(runner.commands.get(1).contains(SEGMENT_NAME));

        // The PSNR comparison renders the recorded frame at the second offset.
        assertTrue(runner.commands.get(2).contains("-ss 90"));
        assertTrue(runner.commands.get(2).contains(SEGMENT_NAME));
        assertTrue(runner.commands.get(2).endsWith(".png"));

        // ... against a fresh frame of a short new connection to the camera itself.
        assertTrue(runner.commands.get(3).contains("-rtsp_transport tcp"));
        assertTrue(runner.commands.get(3).contains(CAMERA_URL));
        assertTrue(runner.commands.get(3).contains("-t 3"));
        assertTrue(runner.commands.get(3).endsWith(".png"));

        // The verdict comes from ffmpeg's PSNR report.
        assertTrue(runner.commands.get(4).contains("psnr"));
        assertEquals(20.0, FrozenFrameDetector.MIN_PSNR_DIFFERENCE_DB);

        // Every external call is bounded.
        runner.timeouts.forEach(timeout ->
                assertEquals(FrozenFrameDetector.PROCESS_TIMEOUT_MS, timeout));

        // Temporary frames are always deleted, even after a decisive verdict.
        assertEquals(temporaryFramesBefore, temporaryFrames());
    }

    @Test
    void segmentAgeComesFromTheNameEvenWhenMtimeKeepsMoving() throws IOException {
        // A stuck stream keeps writing the same frame, so the file mtime is always
        // fresh. Only the timestamp in the name tells how old the segment really is.
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        writeSegment(SEGMENT_NAME, 5_000L, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        assertFalse(detector.isStreamFrozen(CAM));
        assertTrue(detector.isStreamFrozen(CAM));
    }

    @Test
    void aStaticSceneBetweenCyclesResetsTheCandidate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR, STATIC_SCENE_PSNR, STUCK_STREAM_PSNR, STUCK_STREAM_PSNR);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        assertFalse(detector.isStreamFrozen(CAM));

        // Scene froze for a while: the candidate must be forgotten.
        assertFalse(detector.isStreamFrozen(CAM));

        assertFalse(detector.isStreamFrozen(CAM));
        assertTrue(detector.isStreamFrozen(CAM));
    }

    @Test
    void staticSceneWithHighPsnrIsNotReported() throws IOException {
        // Compression noise makes the exact hashes of a still scene differ on every
        // sample, but the PSNR between them stays far above the threshold.
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STATIC_SCENE_PSNR);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        assertFalse(detector.isStreamFrozen(CAM));
        assertFalse(detector.isStreamFrozen(CAM));
        assertEquals(2 * COMMANDS_PER_CYCLE, runner.commands.size());
    }

    @Test
    void movingFramesInsideTheSegmentAreNotReported() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, OTHER_HASH);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));

        // Healthy segments never pay for a connection to the camera.
        assertEquals(2, runner.commands.size());
    }

    @Test
    void segmentYoungerThanTheMinimumAgeIsSkipped() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        writeSegment(segmentNameAgo(FRESH_MS), 5_000L, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertTrue(runner.commands.isEmpty());
    }

    @Test
    void segmentWithoutEnoughDataIsSkipped() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, 1024L);

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertTrue(runner.commands.isEmpty());
    }

    @Test
    void missingSegmentFileIsNotReported() {
        ProcessRunnerStub runner = new ProcessRunnerStub();

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertTrue(runner.commands.isEmpty());
    }

    @Test
    void processFailureIsIndeterminate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.failure = new IOException("Command timed out after 15000ms: ffmpeg");
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
    }

    @Test
    void outputWithoutMd5IsIndeterminate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.plainOutput = "moov atom not found" + System.lineSeparator();
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
    }

    @Test
    void psnrReportWithoutNumericValueIsIndeterminate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnrOutput = "[Parsed_psnr_0 @ 0x0] Error configuring the psnr filter"
                + System.lineSeparator();
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        // No usable number means no verdict: the camera must be left alone.
        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertFalse(detector(runner).isStreamFrozen(CAM));
    }

    @Test
    void frameExtractionFailureIsIndeterminate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        runner.pngFailure = new IOException("Command timed out after 15000ms: ffmpeg");
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertFalse(detector(runner).isStreamFrozen(CAM));
    }

    @Test
    void frameFileThatIsNotAPngIsIndeterminate() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.psnr(STUCK_STREAM_PSNR);
        runner.pngCorrupt = true;
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertFalse(detector(runner).isStreamFrozen(CAM));
    }

    @Test
    void newestSegmentOfThatCameraIsTheOneSampled() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, OTHER_HASH);
        writeSegment(CAM + "2026-12-21_09-00-00.mkv", OLD_ENOUGH_MS + 60_000L, ENOUGH_BYTES);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        // Newest file in the folder, but it belongs to another camera.
        writeSegment(OTHER_SEGMENT_NAME, 150_000L, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));

        assertEquals(2, runner.commands.size());
        assertTrue(runner.commands.get(0).contains(SEGMENT_NAME));
        assertFalse(runner.commands.get(0).contains(OTHER_SEGMENT_NAME));
    }

    @Test
    void disabledCameraIsNeverSampled() throws IOException {
        RtspProperties.Camera disabled = camera(CAM);
        disabled.setEnabled(false);
        ProcessRunnerStub runner = new ProcessRunnerStub();
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner, disabled).isStreamFrozen(CAM));
        assertTrue(runner.commands.isEmpty());
    }

    @Test
    void unknownCameraIsNeverSampled() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen("outra-camera"));
        assertTrue(runner.commands.isEmpty());
    }

    private void writeSegment(String name, long ageMs, long bytes) throws IOException {
        Path segment = tempDir.resolve(name);
        Files.write(segment, new byte[(int) bytes]);
        Files.setLastModifiedTime(segment, FileTime.fromMillis(System.currentTimeMillis() - ageMs));
    }

    private String segmentNameAgo(long ageMs) {
        return CAM + java.time.LocalDateTime.now().minusNanos(ageMs * 1_000_000L).
                format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".mkv";
    }

    /** Names of the temporary frames still lying around in the system temp folder. */
    private Set<String> temporaryFrames() throws IOException {
        try (var files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.
                    filter(path -> path.getFileName().toString().startsWith("rtsp-recorder-frame-")).
                    map(path -> path.getFileName().toString()).
                    collect(Collectors.toUnmodifiableSet());
        }
    }

    private FrozenFrameDetector detector(ProcessRunner runner) {
        return detector(runner, camera(CAM));
    }

    private FrozenFrameDetector detector(ProcessRunner runner, RtspProperties.Camera... cameras) {
        RtspProperties rtspProperties = new RtspProperties();
        rtspProperties.setCameras(List.of(cameras));
        rtspProperties.setBinaryPath("ffmpeg");

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tempDir.toString());

        return new FrozenFrameDetector(
                new JavaRtspProperties(rtspProperties, storageProperties, new RcloneProperties()),
                new PropertiesUtil(),
                runner);
    }

    private static RtspProperties.Camera camera(String name) {
        RtspProperties.Camera camera = new RtspProperties.Camera();
        camera.setName(name);
        camera.setUrl(CAMERA_URL);
        return camera;
    }

    /** Scripted ProcessRunner: answers by command kind, records every call. */
    private static class ProcessRunnerStub implements ProcessRunner {
        private static final byte[] PNG_MAGIC = {
                (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

        private final List<String> commands = new ArrayList<>();
        private final List<Long> timeouts = new ArrayList<>();
        private final Map<Integer, String> segmentHashes = new HashMap<>();
        private final List<Double> psnrValues = new ArrayList<>();
        private int psnrIndex;
        private String psnrOutput;
        private String plainOutput;
        private IOException failure;
        private IOException pngFailure;
        private boolean pngCorrupt;

        @Override
        public String run(List<String> command, long timeoutMs) throws IOException {
            commands.add(String.join(" ", command));
            timeouts.add(timeoutMs);

            if (failure != null) {
                throw failure;
            }

            if (plainOutput != null) {
                return plainOutput;
            }

            if (command.contains("psnr")) {
                return psnrReport();
            }

            final String target = command.get(command.size() - 1);
            if (target.endsWith(".png")) {
                writeFrame(Path.of(target));
                return "";
            }

            final int offsetIndex = command.indexOf("-ss");
            return output(segmentHashes.get(Integer.parseInt(command.get(offsetIndex + 1))));
        }

        private void segmentHash(int offsetSeconds, String hash) {
            segmentHashes.put(offsetSeconds, hash);
        }

        /** PSNR values returned in order; the last one repeats for later cycles. */
        private void psnr(double... values) {
            for (double value : values) {
                psnrValues.add(value);
            }
        }

        private String psnrReport() {
            if (psnrOutput != null) {
                return psnrOutput;
            }

            if (psnrValues.isEmpty()) {
                return "[Parsed_psnr_0 @ 0x0] no frames" + System.lineSeparator();
            }

            final double value = psnrValues.get(Math.min(psnrIndex, psnrValues.size() - 1));
            psnrIndex++;

            final String number = value == Double.POSITIVE_INFINITY
                    ? "inf"
                    : String.format(Locale.ROOT, "%.6f", value);

            return "[Parsed_psnr_0 @ 0x0] PSNR y:" + number + " u:" + number + " v:" + number
                    + " average:" + number + " min:" + number + " max:" + number
                    + System.lineSeparator();
        }

        private void writeFrame(Path target) throws IOException {
            if (pngFailure != null) {
                throw pngFailure;
            }

            Files.write(target, pngCorrupt
                    ? "definitely not a png".getBytes(StandardCharsets.UTF_8)
                    : PNG_MAGIC);
        }

        private static String output(String hash) {
            return hash == null ? null : "MD5=" + hash + System.lineSeparator();
        }
    }
}
