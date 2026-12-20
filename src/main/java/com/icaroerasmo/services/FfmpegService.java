package com.icaroerasmo.services;

import com.icaroerasmo.enums.MessagesEnum;
import com.icaroerasmo.messaging.NotificationPublisher;
import com.icaroerasmo.parsers.FfmpegCommandParser;
import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.runners.FfmpegRunner;
import com.icaroerasmo.storage.FutureStorage;
import com.icaroerasmo.util.FfmpegUtil;
import com.icaroerasmo.util.HardwareAccelerationDetector;
import com.icaroerasmo.util.PropertiesUtil;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Stream;

@Log4j2
@Service
@RequiredArgsConstructor
public class FfmpegService {

    private final JavaRtspProperties javaRtspProperties;
    private final ExecutorService executorService;
    private final FfmpegRunner ffmpegRunner;
    private final PropertiesUtil propertiesUtil;
    private final FutureStorage futureStorage;
    private final FfmpegUtil ffmpegUtil;
    private final NotificationPublisher publisher;

    private RtspProperties.HardwareAcceleration resolvedHardwareAcceleration;

    @SneakyThrows
    @PostConstruct
    public void init() {

        log.info("Starting ffmpeg service");

        final StorageProperties storageProperties = javaRtspProperties.getStorageProperties();

        try (Stream<Path> allFiles = Files.list(Paths.get(storageProperties.getTmpFolder()))) {

            final List<String> mkvFiles = allFiles.
                    filter(f -> f.toString().endsWith(".mkv")).
                    map(f -> f.getName(f.getNameCount()-1).toString()).
                    toList();

            ffmpegUtil.moveFilesToRecordsFolder(mkvFiles);

        } catch (Exception e) {
            log.error("Error listing files in tmp folder: {}", e.getMessage());
            log.debug("Error listing files in tmp folder: {}", e.getMessage(), e);
            throw new RuntimeException("Error listing files in tmp folder", e);
        }

        final RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();

        resolvedHardwareAcceleration = HardwareAccelerationDetector.resolve(
                rtspProperties.getHardwareAcceleration(), rtspProperties.getVaapiDevice());
        log.info("Hardware acceleration: {} (configured: {})",
                resolvedHardwareAcceleration, rtspProperties.getHardwareAcceleration());

        // Cameras explicitly disabled in the config are skipped entirely: no ffmpeg
        // process is spawned for them and the health checker ignores them (see
        // CamCheckerScheduledTask), so a broken camera costs no CPU at all.
        final List<RtspProperties.Camera> enabledCameras = rtspProperties.getCameras().stream().
                filter(RtspProperties.Camera::isEnabled).
                toList();

        // Remove stale done-segments lists left over from a previous run. The list is
        // only rewritten when a segment completes, so a stale one would make the
        // health checker think the new processes are zombies and kill them in a loop
        // right before their first segment finishes, blocking recording forever.
        enabledCameras.forEach(camera -> deleteDoneSegmentsList(camera.getName()));

        enabledCameras.stream().
                map(this::parseCamInfo).
                forEach(this::ffmpegFutureSubmitter);

        log.info("All cameras started.");
    }

    public void start(String camName) {
        final RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();

        // Defense in depth: never spawn ffmpeg for a camera that is disabled (or no
        // longer present) in the config, even if someone calls start() directly.
        final boolean startable = rtspProperties.getCameras().stream().
                anyMatch(camera -> camName.equals(camera.getName()) && camera.isEnabled());

        if (!startable) {
            log.warn("Cam {}: camera is disabled or not configured, refusing to start.", camName);
            return;
        }

        // Clean up any existing state for this camera before starting a fresh one.
        // This guarantees the old ffmpeg process is killed and the old runner task
        // is cancelled, so we never end up with multiple ffmpeg processes per camera.
        stop(camName);

        // Same rationale as in init(): a stale done-segments list would keep the
        // checker restarting this camera forever. Removing it gives the fresh ffmpeg
        // process a clean baseline to rewrite once its first segment completes.
        deleteDoneSegmentsList(camName);

        rtspProperties.getCameras().stream().
                filter(camera -> camera.getName().equals(camName)).
                map(this::parseCamInfo).
                forEach(this::ffmpegFutureSubmitter);
    }

    void deleteDoneSegmentsList(String camName) {
        try {
            final Path segmentsList = Paths.get(
                    javaRtspProperties.getStorageProperties().getTmpFolder(),
                    "." + camName + "_done_segments");

            // Move whatever the list still references before dropping it: the list is
            // rewritten from scratch by the next segment, so anything left only here
            // would become an orphan in tmp the moment the file is deleted.
            if (Files.exists(segmentsList)) {
                final List<String> listedSegments = Files.readAllLines(segmentsList);
                if (!listedSegments.isEmpty()) {
                    try {
                        ffmpegUtil.moveFilesToRecordsFolder(listedSegments);
                    } catch (Exception e) {
                        log.warn("Cam {}: could not move listed segments before removing the list: {}",
                                camName, e.getMessage());
                    }
                }
            }

            if (Files.deleteIfExists(segmentsList)) {
                log.info("Cam {}: removed stale done-segments list from previous run.", camName);
            }
        } catch (Exception e) {
            log.warn("Cam {}: could not remove stale done-segments list: {}", camName, e.getMessage());
        }
    }

    public void stop(String camName) {

        // Kill the running ffmpeg process first so the runner's waitFor() returns.
        Process process = futureStorage.getProcess(camName);
        if (process != null && process.isAlive()) {
            log.warn("Cam {}: destroying existing process pid {}", camName, process.pid());
            process.destroyForcibly();
        }

        // Cancel the runner futures so the task is interrupted and stops its retry loop.
        Map<String, Future<?>> futureMap = futureStorage.get(camName);
        if (futureMap != null) {
            futureMap.values().forEach(future -> future.cancel(true));
        }

        futureStorage.delete(camName);
    }

    @PreDestroy
    public void destroy() {
        log.info("Stopping ffmpeg service");
        executorService.shutdownNow();
    }

    private Map.Entry<String, FfmpegCommandParser.FfmpegCommandParserBuilder> parseCamInfo(RtspProperties.Camera camera) {
        final RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();
        final StorageProperties storageProperties = javaRtspProperties.getStorageProperties();
        return Map.entry(camera.getName(),
                FfmpegCommandParser.builder().
                        cameraName(camera.getName()).
                        binaryPath(rtspProperties.getBinaryPath()).
                        hardwareAcceleration(resolvedHardwareAcceleration).
                        maxRetries(rtspProperties.getMaxRetries()).
                        retryWait(rtspProperties.getRetryWait()).
                        transportProtocol(camera.getProtocol()).
                        url(propertiesUtil.cameraUrlParser(camera)).
                        doneSegmentsListSize(20).
                        tmpPath(storageProperties.getTmpFolder()).
                        timeout(rtspProperties.getTimeout()).
                        vaapiDevice(rtspProperties.getVaapiDevice()).
                        videoDuration(rtspProperties.getVideoDuration())
        );
    }

    @SneakyThrows
    private void ffmpegFutureSubmitter(Map.Entry<String, FfmpegCommandParser.FfmpegCommandParserBuilder> entry) {

        log.info("Camera {} initiating...", entry.getKey());
        publisher.publishText(MessagesEnum.CAM_INITIATING, entry.getKey());

        Future<Void> future = executorService.submit(() -> ffmpegRunner.run(entry.getKey(), entry.getValue()));
        futureStorage.put(entry.getKey(), "main", future);
        futureStorage.putStartTime(entry.getKey(), System.currentTimeMillis());

    }
}
