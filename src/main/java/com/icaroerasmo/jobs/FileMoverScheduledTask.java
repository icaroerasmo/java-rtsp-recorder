package com.icaroerasmo.jobs;

import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.FfmpegUtil;
import com.icaroerasmo.util.PropertiesUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@Log4j2
@Component
@RequiredArgsConstructor
public class FileMoverScheduledTask {

    private final FfmpegUtil ffmpegUtil;
    private final JavaRtspProperties javaRtspProperties;
    private final PropertiesUtil propertiesUtil;

    @Scheduled(fixedDelayString =
            "#{@propertiesUtil.durationParser(" +
            "@storageProperties.fileMoverInterval, " +
            "T(java.util.concurrent.TimeUnit).MILLISECONDS)}")
    public void filesMover() {

        log.info("Started job to move files to records folder");

        final StorageProperties storageProperties = javaRtspProperties.getStorageProperties();
        final RtspProperties rtspProperties = javaRtspProperties.getRtspProperties();
        final List<RtspProperties.Camera> cameras = rtspProperties.getCameras().stream()
                .filter(RtspProperties.Camera::isEnabled)
                .toList();

        final long videoDurationMs = Long.parseLong(
                propertiesUtil.durationParser(rtspProperties.getVideoDuration(), TimeUnit.MILLISECONDS));

        final Path tmpFolder = Paths.get(storageProperties.getTmpFolder());
        final Set<Path> listedSegments = new HashSet<>();

        cameras.forEach(cam -> {
            final Path segmentsFile = tmpFolder.resolve(".%s_done_segments".formatted(cam.getName()));
            try {

                if (!Files.exists(segmentsFile)) {
                    log.warn("Cam {} has no done segments file yet. Skipping.", cam.getName());
                    return;
                }

                List<String> fileList = Files.readAllLines(segmentsFile);

                if(fileList.isEmpty()) {
                    return;
                }

                fileList.forEach(fileName -> listedSegments.add(
                        tmpFolder.resolve(fileName).toAbsolutePath().normalize()));

                ffmpegUtil.moveFilesToRecordsFolder(fileList);

            } catch (Exception e) {
                log.error("Error moving files for cam {}: {}", cam.getName(), e.getMessage());
                log.debug("Error moving files for cam {}", cam.getName(), e);
            }
        });

        moveOrphanSegments(tmpFolder, listedSegments, videoDurationMs);

        ffmpegUtil.deleteEmptyFolders(Paths.get(storageProperties.getRecordsFolder()));

        log.info("Finished job to move files to records folder");
    }

    /**
     * Moves segments left behind in tmp by a muxer restart. A restart rewrites the
     * done-segments list from scratch, so closed files that were only referenced by the
     * previous list would never be picked up again and would pile up until the next boot.
     * Only files older than twice the segment duration are considered, which guarantees
     * the muxer is no longer writing them. Files still referenced by a list are skipped.
     */
    private void moveOrphanSegments(Path tmpFolder, Set<Path> listedSegments, long videoDurationMs) {

        final long staleBefore = System.currentTimeMillis() - (2 * videoDurationMs);

        try (Stream<Path> files = Files.list(tmpFolder)) {
            files.filter(path -> path.getFileName().toString().endsWith(".mkv"))
                    .filter(path -> lastModifiedMillis(path) < staleBefore)
                    .filter(path -> !listedSegments.contains(path.toAbsolutePath().normalize()))
                    .forEach(this::moveOrphanSegment);
        } catch (Exception e) {
            log.error("Error looking for orphan segments in {}: {}", tmpFolder, e.getMessage());
            log.debug("Error looking for orphan segments in {}", tmpFolder, e);
        }
    }

    private void moveOrphanSegment(Path segment) {
        try {
            log.info("Moving orphan segment: {}", segment.getFileName());
            ffmpegUtil.moveFilesToRecordsFolder(List.of(segment.getFileName().toString()));
        } catch (Exception e) {
            log.error("Error moving orphan segment {}: {}", segment.getFileName(), e.getMessage());
            log.debug("Error moving orphan segment {}", segment.getFileName(), e);
        }
    }

    private long lastModifiedMillis(Path path) {
        try {
            return path.toFile().lastModified();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }
}
