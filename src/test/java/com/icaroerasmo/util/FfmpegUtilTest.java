package com.icaroerasmo.util;

import com.icaroerasmo.properties.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegUtilTest {

    // extractInfoFromFileName and deleteEmptyFolders do not touch storage properties.
    private final FfmpegUtil ffmpegUtil = new FfmpegUtil(null, null);

    @Test
    void extractsInfoFromFileName() {
        Map<String, String> info = ffmpegUtil.extractInfoFromFileName("cam1_2024-05-20_14-30-10.mkv");

        assertEquals("cam1_", info.get("camName"));
        assertEquals("2024", info.get("year"));
        assertEquals("5", info.get("month"));
        assertEquals("20", info.get("day"));
        assertEquals("14", info.get("hour"));
        assertEquals("30", info.get("minute"));
        assertEquals("10", info.get("second"));
        assertEquals(7, info.size());
    }

    @Test
    void extractsCamNameContainingUnderscores() {
        Map<String, String> info = ffmpegUtil.extractInfoFromFileName("garage_back_2024-01-01_00-00-00.mkv");
        assertEquals("garage_back_", info.get("camName"));
        assertEquals("2024", info.get("year"));
        assertEquals("1", info.get("month"));
    }

    @Test
    void throwsOnNonMatchingFileName() {
        assertThrows(IllegalArgumentException.class,
                () -> ffmpegUtil.extractInfoFromFileName("cam1.mkv"));
        assertThrows(IllegalArgumentException.class,
                () -> ffmpegUtil.extractInfoFromFileName("cam1_2024-05-20_14-30-10.mp4"));
        assertThrows(IllegalArgumentException.class,
                () -> ffmpegUtil.extractInfoFromFileName(""));
    }

    @Test
    void deletesTopLevelEmptyFolder(@TempDir Path tempDir) throws IOException {
        Path emptyDir = Files.createDirectory(tempDir.resolve("empty"));
        Path file = Files.write(tempDir.resolve("keep.txt"), new byte[]{1});

        ffmpegUtil.deleteEmptyFolders(tempDir);

        assertFalse(Files.exists(emptyDir));
        assertTrue(Files.exists(file));
    }

    @Test
    void deletesInnermostEmptyFoldersInSinglePass(@TempDir Path tempDir) throws IOException {
        Path a = Files.createDirectories(tempDir.resolve("a/b/c"));

        ffmpegUtil.deleteEmptyFolders(tempDir);

        // Only the innermost empty folder is removed in one pass.
        assertFalse(Files.exists(a));
        assertTrue(Files.exists(tempDir.resolve("a/b")));

        // A second pass removes the now-empty parent.
        ffmpegUtil.deleteEmptyFolders(tempDir);
        assertFalse(Files.exists(tempDir.resolve("a/b")));
    }

    @Test
    void keepsFoldersContainingFiles(@TempDir Path tempDir) throws IOException {
        Path dirWithFile = Files.createDirectories(tempDir.resolve("hasfiles"));
        Files.write(dirWithFile.resolve("segment.mkv"), new byte[]{1, 2, 3});

        ffmpegUtil.deleteEmptyFolders(tempDir);

        assertTrue(Files.exists(dirWithFile));
    }

    @Test
    void deletesOldestExistingRecordsWhenFolderExceedsMaxSize(@TempDir Path tempDir) throws IOException {
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        Path records = Files.createDirectories(tempDir.resolve("records"));

        Path oldest = Files.write(records.resolve("old_2024-05-20_14-00-00.mkv"), new byte[2048]);
        Files.setLastModifiedTime(oldest, FileTime.fromMillis(0L));
        Path newest = Files.write(records.resolve("new_2024-05-20_14-00-01.mkv"), new byte[1024]);
        Files.setLastModifiedTime(newest, FileTime.fromMillis(60_000L));

        Files.write(tmp.resolve("cam1_2024-05-20_14-30-10.mkv"), new byte[1024]);

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmp.toString());
        storageProperties.setRecordsFolder(records.toString());
        storageProperties.setMaxRecordsFolderSize("3KB");
        // This test moves a 1KB segment on purpose: disable the small-segment filter.
        storageProperties.setMinSegmentSize("0B");

        FfmpegUtil ffmpegUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());
        ffmpegUtil.moveFilesToRecordsFolder(List.of("cam1_2024-05-20_14-30-10.mkv"));

        assertFalse(Files.exists(oldest),
                "Oldest records must be deleted to comply with max records folder size");
        assertTrue(Files.exists(newest),
                "Newest existing records must be kept when deleting above the cap");
        assertFalse(Files.exists(tmp.resolve("cam1_2024-05-20_14-30-10.mkv")),
                "Moved file must leave the tmp folder");
        assertTrue(propertiesUtil.sizeOfFile(records) <= 3072L,
                "Records folder must comply with max records folder size after deletion");
    }

    @Test
    void releasesIndexLockWhenSizeComputationFailsDuringCapEnforcement(@TempDir Path tempDir) throws IOException {
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        Path records = Files.createDirectories(tempDir.resolve("records"));

        Path oldest = Files.write(records.resolve("old_2024-05-20_14-00-00.mkv"), new byte[2048]);
        Files.setLastModifiedTime(oldest, FileTime.fromMillis(0L));

        Files.write(tmp.resolve("cam1_2024-05-20_14-30-10.mkv"), new byte[1024]);

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmp.toString());
        storageProperties.setRecordsFolder(records.toString());
        storageProperties.setMaxRecordsFolderSize("3KB");
        // This test moves a 1KB segment on purpose: disable the small-segment filter.
        storageProperties.setMinSegmentSize("0B");

        AtomicInteger sizeCalls = new AtomicInteger();
        PropertiesUtil failingOnce = new PropertiesUtil() {
            @Override
            public long sizeOfFile(Path path) {
                // The third call happens inside deleteOldestFiles, with the
                // index lock held (equivalent to listFiles() returning null).
                if (sizeCalls.incrementAndGet() == 3) {
                    throw new NullPointerException("simulated size listing failure");
                }
                return super.sizeOfFile(path);
            }
        };

        FfmpegUtil failingUtil = new FfmpegUtil(storageProperties, failingOnce);
        failingUtil.moveFilesToRecordsFolder(List.of("cam1_2024-05-20_14-30-10.mkv"));

        assertFalse(failingUtil.getIndexFileLock().isLocked(),
                "A failure while enforcing the cap must never leave the index lock held forever");

        // The next mover cycle must still be able to write the index and move files.
        String nextSegment = "cam1_2024-05-20_14-30-11.mkv";
        Path nextPath = Files.write(tmp.resolve(nextSegment), new byte[1024]);
        Files.setLastModifiedTime(nextPath, FileTime.fromMillis(System.currentTimeMillis() + 60_000L));
        FfmpegUtil healthyUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());
        healthyUtil.moveFilesToRecordsFolder(List.of(nextSegment));

        assertFalse(Files.exists(tmp.resolve(nextSegment)));
        assertTrue(fileExistsUnder(records, nextSegment),
                "Mover must keep working after a transient cap-enforcement failure");
    }

    @Test
    void discardsSegmentSmallerThanMinimumSizeWithoutMovingOrIndexing(@TempDir Path tempDir) throws IOException {
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        Path records = Files.createDirectories(tempDir.resolve("records"));

        String small = "cam1_2024-05-20_14-30-10.mkv";
        Files.write(tmp.resolve(small), new byte[4096]);

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmp.toString());
        storageProperties.setRecordsFolder(records.toString());
        storageProperties.setMaxRecordsFolderSize("10GB");
        storageProperties.setMinSegmentSize("1MB");

        FfmpegUtil ffmpegUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());
        ffmpegUtil.moveFilesToRecordsFolder(List.of(small));

        assertFalse(Files.exists(tmp.resolve(small)),
                "Segment below the minimum size must be deleted from tmp");
        assertFalse(fileExistsUnder(records, small),
                "Segment below the minimum size must never reach the records folder");
        assertFalse(Files.exists(records.resolve(FfmpegUtil.INDEX)),
                "Segment below the minimum size must not be written to the index");
    }

    @Test
    void movesSegmentAtOrAboveMinimumSize(@TempDir Path tempDir) throws IOException {
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        Path records = Files.createDirectories(tempDir.resolve("records"));

        String segment = "cam1_2024-05-20_14-30-10.mkv";
        Files.write(tmp.resolve(segment), new byte[2048]);

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmp.toString());
        storageProperties.setRecordsFolder(records.toString());
        storageProperties.setMaxRecordsFolderSize("10GB");
        storageProperties.setMinSegmentSize("1KB");

        FfmpegUtil ffmpegUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());
        ffmpegUtil.moveFilesToRecordsFolder(List.of(segment));

        assertFalse(Files.exists(tmp.resolve(segment)),
                "Segment at or above the minimum size must leave the tmp folder");
        assertTrue(fileExistsUnder(records, segment),
                "Segment at or above the minimum size must be moved to records");
        assertTrue(Files.exists(records.resolve(FfmpegUtil.INDEX)),
                "Segment at or above the minimum size must be indexed");
    }

    @Test
    void ignoresMissingFileInsteadOfFailingWhenMinimumSizeFilterRuns(@TempDir Path tempDir) throws IOException {
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        Path records = Files.createDirectories(tempDir.resolve("records"));

        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setTmpFolder(tmp.toString());
        storageProperties.setRecordsFolder(records.toString());
        storageProperties.setMaxRecordsFolderSize("10GB");
        storageProperties.setMinSegmentSize("1MB");

        FfmpegUtil ffmpegUtil = new FfmpegUtil(storageProperties, new PropertiesUtil());
        ffmpegUtil.moveFilesToRecordsFolder(List.of("cam1_2024-05-20_14-30-10.mkv"));

        assertFalse(fileExistsUnder(records, "cam1_2024-05-20_14-30-10.mkv"));
        assertFalse(Files.exists(records.resolve(FfmpegUtil.INDEX)));
    }

    private static boolean fileExistsUnder(Path root, String fileName) throws IOException {
        try (var files = Files.walk(root)) {
            return files.anyMatch(path -> path.getFileName().toString().equals(fileName));
        }
    }

    private final PropertiesUtil propertiesUtil = new PropertiesUtil();
}
