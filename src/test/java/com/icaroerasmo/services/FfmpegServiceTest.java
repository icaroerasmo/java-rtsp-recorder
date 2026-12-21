package com.icaroerasmo.services;

import com.icaroerasmo.properties.JavaRtspProperties;
import com.icaroerasmo.properties.RcloneProperties;
import com.icaroerasmo.properties.RtspProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.FfmpegUtil;
import com.icaroerasmo.util.PropertiesUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegServiceTest {

    private static final String LISTED_SEGMENT = "camA_2024-05-20_14-30-10.mkv";

    @Test
    void deleteDoneSegmentsListMovesListedSegmentsBeforeRemovingList(@TempDir Path tempDir) throws IOException {
        Path tmpFolder = Files.createDirectories(tempDir.resolve("tmp"));
        Path recordsFolder = Files.createDirectories(tempDir.resolve("records"));

        Files.write(tmpFolder.resolve(LISTED_SEGMENT), new byte[]{1});
        Files.write(tmpFolder.resolve(".camA_done_segments"), List.of(LISTED_SEGMENT));

        service(tmpFolder, recordsFolder).deleteDoneSegmentsList("camA");

        assertFalse(Files.exists(tmpFolder.resolve(".camA_done_segments")));
        assertFalse(Files.exists(tmpFolder.resolve(LISTED_SEGMENT)));
        assertTrue(fileExistsUnder(recordsFolder, LISTED_SEGMENT));
    }

    @Test
    void deleteDoneSegmentsListRemovesListEvenWhenListedSegmentIsGone(@TempDir Path tempDir) throws IOException {
        Path tmpFolder = Files.createDirectories(tempDir.resolve("tmp"));
        Path recordsFolder = Files.createDirectories(tempDir.resolve("records"));

        Files.write(tmpFolder.resolve(".camA_done_segments"), List.of(LISTED_SEGMENT));

        service(tmpFolder, recordsFolder).deleteDoneSegmentsList("camA");

        assertFalse(Files.exists(tmpFolder.resolve(".camA_done_segments")));
    }

    @Test
    void deleteDoneSegmentsListWithoutListIsNoOp(@TempDir Path tempDir) throws IOException {
        Path tmpFolder = Files.createDirectories(tempDir.resolve("tmp"));
        Path recordsFolder = Files.createDirectories(tempDir.resolve("records"));

        service(tmpFolder, recordsFolder).deleteDoneSegmentsList("camA");

        assertFalse(Files.exists(tmpFolder.resolve(".camA_done_segments")));
    }

    private static FfmpegService service(Path tmpFolder, Path recordsFolder) {
        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmpFolder.toString());
        storageProperties.setRecordsFolder(recordsFolder.toString());
        storageProperties.setMaxRecordsFolderSize("10GB");
        // Keep the small-segment filter out of the way: these tests move tiny files.
        storageProperties.setMinSegmentSize("0B");

        RtspProperties rtspProperties = new RtspProperties();
        JavaRtspProperties javaRtspProperties =
                new JavaRtspProperties(rtspProperties, storageProperties, new RcloneProperties());
        FfmpegUtil ffmpegUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());

        return new FfmpegService(javaRtspProperties, null, null, null, null, ffmpegUtil, null);
    }

    private static boolean fileExistsUnder(Path root, String fileName) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.anyMatch(path -> path.getFileName().toString().equals(fileName));
        }
    }
}
