package com.icaroerasmo.jobs;

import com.icaroerasmo.enums.MessagesEnum;
import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.services.FfmpegService;
import com.icaroerasmo.services.FrozenFrameDetector;
import com.icaroerasmo.storage.FutureStorage;
import com.icaroerasmo.messaging.NotificationPublisher;
import com.icaroerasmo.util.PropertiesUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@Log4j2
@Component
@RequiredArgsConstructor
public class CamCheckerScheduledTask {

    private final NotificationPublisher publisher;
    private final JavaRtspProperties javaRtspProperties;
    private final FutureStorage futureStorage;
    private final FfmpegService ffmpegService;
    private final PropertiesUtil propertiesUtil;
    private final FrozenFrameDetector frozenFrameDetector;

    @Scheduled(fixedDelay = 60000)
    public void checkIfCamsAreOnline() {
        RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();
        StorageProperties storageProperties = javaRtspProperties.getStorageProperties();
        long videoDurationMs = Long.parseLong(propertiesUtil.durationParser(rtspProperties.getVideoDuration(), TimeUnit.MILLISECONDS));
        long staleThresholdMs = videoDurationMs * 3;

        for (RtspProperties.Camera camera : rtspProperties.getCameras()) {

            // Disabled cameras are never started, so there is nothing to check (and
            // restarting them here would keep spawning ffmpeg for a camera the operator
            // deliberately turned off).
            if (!camera.isEnabled()) {
                continue;
            }

            String camName = camera.getName();
            try {
                checkCam(camName, storageProperties.getTmpFolder(), staleThresholdMs, videoDurationMs);
            } catch (Exception e) {
                log.error("Cam {}: unexpected error during health check. Isolating camera and continuing with others.", camName);
                log.debug("Cam {}: unexpected error during health check", camName, e);
            }
        }
    }

    private void checkCam(String camName, String tmpFolder, long staleThresholdMs, long videoDurationMs) {

        // 1. Check if the Future is running
        if (!futureStorage.isRunning(camName)) {
            log.warn("Cam {} is not running (future not active)...", camName);
            publisher.publishText(MessagesEnum.CAM_CHECKER_NOT_RUNNING, camName);
            futureStorage.delete(camName);
            ffmpegService.start(camName);
            return;
        }

        // 2. Future is running — check if segmenter is actually producing segments
        // The segment list file (.camName_done_segments) only updates when a segment completes,
        // making it the true health indicator. The video file keeps getting written to even
        // when the segmenter is stuck, so checking its lastModified is unreliable.
        long segmentListAge = getSegmentListAge(camName, tmpFolder);
        long processAge = System.currentTimeMillis() - futureStorage.getStartTime(camName);

        if (segmentListAge < 0) {
            // No list at all: a freshly (re)started process may still be completing its
            // first segment, but one that is older than the stale threshold never
            // produced anything and must not keep unlimited immunity just because the
            // list file does not exist yet.
            if (processAge <= staleThresholdMs) {
                log.debug("Cam {}: no segment list found yet, process is {}ms old (threshold {}ms), skipping staleness check",
                        camName, processAge, staleThresholdMs);
                return;
            }

            log.warn("Cam {}: running for {}ms without producing any segment (threshold: {}ms). Killing zombie and restarting...",
                    camName, processAge, staleThresholdMs);
            killAndRestart(camName);
            return;
        }

        // Cooldown: give a freshly (re)started process time to complete its first
        // segment before judging it stale. Without this, a stale segment list left
        // over from a previous run makes the checker kill the new process every 60s
        // before it can ever finish a segment, creating an unrecoverable restart loop.
        if (processAge < videoDurationMs) {
            log.debug("Cam {}: process started {}ms ago (< {}ms), skipping staleness check", camName, processAge, videoDurationMs);
            return;
        }

        if (segmentListAge > staleThresholdMs) {
            log.warn("Cam {} is running but segment list was last updated {}ms ago (threshold: {}ms). Killing zombie and restarting...",
                    camName, segmentListAge, staleThresholdMs);
            killAndRestart(camName);
            return;
        }

        log.debug("Cam {}: segment list updated {}ms ago — healthy", camName, segmentListAge);

        // 4. A stuck RTSP connection keeps closing segments, so the list above stays
        // fresh forever while every stored frame is the same frozen picture. Sample
        // two frames from the segment being written and, if they match, compare them
        // with a fresh connection to the camera before deciding anything.
        if (frozenFrameDetector.isStreamFrozen(camName)) {
            log.warn("Cam {}: recorded frames are frozen while the live source still advances. Killing stuck stream and restarting...",
                    camName);
            killAndRestart(camName);
        }
    }

    private void killAndRestart(String camName) {
        publisher.publishText(MessagesEnum.CAM_CHECKER_NOT_RECORDING, camName);

        Process zombieProcess = futureStorage.getProcess(camName);
        if (zombieProcess != null) {
            log.warn("Cam {}: destroying zombie process pid {}", camName, zombieProcess.pid());
            zombieProcess.destroyForcibly();
        }

        futureStorage.delete(camName);
        ffmpegService.start(camName);
    }

    private long getSegmentListAge(String camName, String tmpFolder) {
        Path segmentListPath = Path.of(tmpFolder, "." + camName + "_done_segments");
        File segmentListFile = segmentListPath.toFile();

        if (!segmentListFile.exists()) {
            return -1;
        }

        return System.currentTimeMillis() - segmentListFile.lastModified();
    }
}
