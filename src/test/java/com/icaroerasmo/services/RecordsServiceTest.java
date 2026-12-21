package com.icaroerasmo.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.icaroerasmo.dto.VideoRecord;
import com.icaroerasmo.properties.RcloneProperties;
import com.icaroerasmo.properties.StorageProperties;
import com.icaroerasmo.util.PropertiesUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordsServiceTest {

    private static final String SMALL_SEGMENT = "cam1_2024-06-20_14-30-10.mkv";
    private static final String BIG_SEGMENT = "cam1_2024-06-20_14-31-10.mkv";

    /** Empty Drive listing: these tests only exercise the local folder. */
    private static final String NO_DRIVE_FILES = "[]";

    @TempDir
    Path tempDir;

    @Test
    void listLocalOmitsSegmentsBelowDefaultMinimumSize() throws IOException {
        Path cameraFolder = cameraFolder();

        // 400KB is the size of the useless segments left behind by a camera failure;
        // a healthy segment weights tens of MB (2MB here to keep the test light).
        Files.write(cameraFolder.resolve(SMALL_SEGMENT), new byte[400 * 1024]);
        Files.write(cameraFolder.resolve(BIG_SEGMENT), new byte[2 * 1024 * 1024]);

        List<VideoRecord> records = service(localStorageProperties(), NO_DRIVE_FILES).listAll();

        assertEquals(1, records.size(), "Segment below the minimum size must not be listed");
        assertEquals(BIG_SEGMENT, records.get(0).getFilename());
        assertEquals(2 * 1024 * 1024, records.get(0).getSize());
        assertTrue(records.get(0).isLocal());
    }

    @Test
    void listLocalUsesConfiguredMinimumSize() throws IOException {
        Path cameraFolder = cameraFolder();

        Files.write(cameraFolder.resolve(SMALL_SEGMENT), new byte[4096]);
        Files.write(cameraFolder.resolve(BIG_SEGMENT), new byte[8192]);

        StorageProperties storageProperties = localStorageProperties();
        storageProperties.setMinSegmentSize("8KB");

        List<VideoRecord> records = service(storageProperties, NO_DRIVE_FILES).listAll();

        assertEquals(1, records.size());
        assertEquals(BIG_SEGMENT, records.get(0).getFilename());
    }

    @Test
    void listLocalFallsBackToDefaultWhenMinimumSizeIsInvalid() throws IOException {
        Path cameraFolder = cameraFolder();

        Files.write(cameraFolder.resolve(SMALL_SEGMENT), new byte[400 * 1024]);
        Files.write(cameraFolder.resolve(BIG_SEGMENT), new byte[2 * 1024 * 1024]);

        StorageProperties storageProperties = localStorageProperties();
        storageProperties.setMinSegmentSize("not-a-size");

        List<VideoRecord> records = service(storageProperties, NO_DRIVE_FILES).listAll();

        assertEquals(1, records.size());
        assertEquals(BIG_SEGMENT, records.get(0).getFilename());
    }

    @Test
    void listDriveOmitsSegmentsBelowMinimumSize() {
        String lsjson = """
                [
                  {"Path":"2024/junho/20/14/cam1_/%s","Name":"%s","Size":12288,"IsDir":false},
                  {"Path":"2024/junho/20/14/cam1_/%s","Name":"%s","Size":73400320,"IsDir":false},
                  {"Path":"2024/junho/20/14/cam1_/thumb.jpg","Name":"thumb.jpg","Size":1024,"IsDir":false}
                ]
                """.formatted(SMALL_SEGMENT, SMALL_SEGMENT, BIG_SEGMENT, BIG_SEGMENT);

        List<VideoRecord> records = service(storagePropertiesWithoutFolder(), lsjson).listAll();

        assertEquals(1, records.size(), "Segment below the minimum size must not be listed");
        assertEquals(BIG_SEGMENT, records.get(0).getFilename());
        assertEquals(73400320, records.get(0).getSize());
        assertEquals("2024/junho/20/14/cam1_/" + BIG_SEGMENT, records.get(0).getDrivePath());
    }

    @Test
    void listAllPrefersLocalCopyWhenBothSidesAreAboveMinimum() throws IOException {
        Path cameraFolder = cameraFolder();
        Files.write(cameraFolder.resolve(BIG_SEGMENT), new byte[2 * 1024 * 1024]);

        String lsjson = """
                [{"Path":"2024/junho/20/14/cam1_/%s","Name":"%s","Size":73400320,"IsDir":false}]
                """.formatted(BIG_SEGMENT, BIG_SEGMENT);

        List<VideoRecord> records = service(localStorageProperties(), lsjson).listAll();

        assertEquals(1, records.size());
        assertTrue(records.get(0).isLocal());
        assertEquals(2 * 1024 * 1024, records.get(0).getSize());
    }

    /** Creates {@code records/2024/<mês>/20/14/cam1_/} using the recorder layout. */
    private Path cameraFolder() throws IOException {
        Path recordsFolder = Files.createDirectories(tempDir.resolve("records"));
        String monthName = Month.of(6).getDisplayName(TextStyle.FULL, Locale.getDefault());
        return Files.createDirectories(Paths.get(
                recordsFolder.toString(), "2024", monthName, "20", "14", "cam1_"));
    }

    private StorageProperties localStorageProperties() {
        StorageProperties storageProperties = storagePropertiesWithoutFolder();
        storageProperties.setRecordsFolder(tempDir.resolve("records").toString());
        return storageProperties;
    }

    private static StorageProperties storagePropertiesWithoutFolder() {
        StorageProperties storageProperties = new StorageProperties();
        storageProperties.setRecordsFolder("/nonexistent/records");
        return storageProperties;
    }

    private static RecordsService service(StorageProperties storageProperties, String lsjson) {
        return new StubbedRecordsService(
                new RcloneProperties(), storageProperties, new ObjectMapper(),
                new PropertiesUtil(), lsjson);
    }

    /** Replaces the {@code rclone lsjson} call so the Drive listing needs no rclone binary. */
    private static class StubbedRecordsService extends RecordsService {

        private final String lsjson;

        StubbedRecordsService(RcloneProperties rcloneProperties, StorageProperties storageProperties,
                              ObjectMapper objectMapper, PropertiesUtil propertiesUtil, String lsjson) {
            super(rcloneProperties, storageProperties, objectMapper, propertiesUtil);
            this.lsjson = lsjson;
        }

        @Override
        String runRcloneLsjson() {
            return lsjson;
        }
    }
}
