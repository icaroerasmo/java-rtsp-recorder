package com.icaroerasmo.services;

import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RcloneProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.PropertiesUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Frozen frame detection without ffmpeg: the {@link ProcessRunner} is scripted, so
 * every branch (frozen stream, static scene, young/missing segment, failures) is
 * exercised deterministically.
 */
class FrozenFrameDetectorTest {

    private static final String CAM = "garagem2";
    private static final String SEGMENT_NAME = CAM + "2026-12-21_10-00-00.mkv";
    private static final String OTHER_SEGMENT_NAME = "garagem12026-12-21_11-00-00.mkv";
    private static final String CAMERA_URL = "rtsp://admin:secret@192.168.1.16:554/onvif1";

    private static final String FROZEN_HASH = "11111111111111111111111111111111";
    private static final String OTHER_HASH = "22222222222222222222222222222222";

    private static final long OLD_ENOUGH_MS = 3 * 60_000L;
    private static final long FRESH_MS = 30_000L;
    private static final long ENOUGH_BYTES = 128 * 1024L;

    @TempDir
    Path tempDir;

    @Test
    void frozenSegmentWithDifferentSourceHashIsReportedAfterTwoCycles() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.sourceHash(OTHER_HASH);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        assertFalse(detector.isStreamFrozen(CAM));
        assertTrue(detector.isStreamFrozen(CAM));

        assertEquals(6, runner.commands.size());

        // Both samples come from the segment being written, 60s apart.
        assertTrue(runner.commands.get(0).contains("-ss 30"));
        assertTrue(runner.commands.get(0).contains(SEGMENT_NAME));
        assertTrue(runner.commands.get(1).contains("-ss 90"));
        assertTrue(runner.commands.get(1).contains(SEGMENT_NAME));

        // The tie-breaker is a short fresh connection to the camera itself.
        assertTrue(runner.commands.get(2).contains("-rtsp_transport tcp"));
        assertTrue(runner.commands.get(2).contains(CAMERA_URL));
        assertTrue(runner.commands.get(2).contains("-t 3"));

        // Every external call is bounded.
        runner.timeouts.forEach(timeout ->
                assertEquals(FrozenFrameDetector.PROCESS_TIMEOUT_MS, timeout));
    }

    @Test
    void segmentAgeComesFromTheNameEvenWhenMtimeKeepsMoving() throws IOException {
        // A stuck stream keeps writing the same frame, so the file mtime is always
        // fresh. Only the timestamp in the name tells how old the segment really is.
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.sourceHash(OTHER_HASH);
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
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        runner.sourceHash(OTHER_HASH);
        assertFalse(detector.isStreamFrozen(CAM));

        // Scene froze for a while: the candidate must be forgotten.
        runner.sourceHash(FROZEN_HASH);
        assertFalse(detector.isStreamFrozen(CAM));

        runner.sourceHash(OTHER_HASH);
        assertFalse(detector.isStreamFrozen(CAM));
        assertTrue(detector.isStreamFrozen(CAM));
    }

    @Test
    void staticSceneWithMatchingSourceHashIsNotReported() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.sourceHash(FROZEN_HASH);
        writeSegment(SEGMENT_NAME, OLD_ENOUGH_MS, ENOUGH_BYTES);
        FrozenFrameDetector detector = detector(runner);

        assertFalse(detector.isStreamFrozen(CAM));
        assertFalse(detector.isStreamFrozen(CAM));
        assertEquals(6, runner.commands.size());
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
        runner.sourceHash(OTHER_HASH);
        writeSegment(segmentNameAgo(FRESH_MS), 5_000L, ENOUGH_BYTES);

        assertFalse(detector(runner).isStreamFrozen(CAM));
        assertTrue(runner.commands.isEmpty());
    }

    @Test
    void segmentWithoutEnoughDataIsSkipped() throws IOException {
        ProcessRunnerStub runner = new ProcessRunnerStub();
        runner.segmentHash(30, FROZEN_HASH);
        runner.segmentHash(90, FROZEN_HASH);
        runner.sourceHash(OTHER_HASH);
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

    /** Scripted ProcessRunner: answers by offset or source, records every call. */
    private static class ProcessRunnerStub implements ProcessRunner {
        private final List<String> commands = new ArrayList<>();
        private final List<Long> timeouts = new ArrayList<>();
        private final Map<Integer, String> segmentHashes = new HashMap<>();
        private String sourceHash;
        private String plainOutput;
        private IOException failure;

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

            if (command.contains("-rtsp_transport")) {
                return output(sourceHash);
            }

            final int offsetIndex = command.indexOf("-ss");
            return output(segmentHashes.get(Integer.parseInt(command.get(offsetIndex + 1))));
        }

        private void segmentHash(int offsetSeconds, String hash) {
            segmentHashes.put(offsetSeconds, hash);
        }

        private void sourceHash(String hash) {
            this.sourceHash = hash;
        }

        private static String output(String hash) {
            return hash == null ? null : "MD5=" + hash + System.lineSeparator();
        }
    }
}
