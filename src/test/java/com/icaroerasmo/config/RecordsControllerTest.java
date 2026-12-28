package com.icaroerasmo.config;

import com.icaroerasmo.services.RecordsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class RecordsControllerTest {

    private static final String FILENAME = "2026-01-01_00-00-00.mkv";
    private static final String DRIVE_PATH = "2026/janeiro/1/0/garagem1/" + FILENAME;
    private static final MediaType VIDEO = MediaType.parseMediaType("video/x-matroska");

    @Mock
    private RecordsService recordsService;

    @TempDir
    Path tempDir;

    private MockMvc mockMvc;
    private Path file;
    private byte[] data;

    @BeforeEach
    void setUp() throws Exception {
        data = new byte[250];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        file = tempDir.resolve(FILENAME);
        Files.write(file, data);
        mockMvc = MockMvcBuilders.standaloneSetup(new RecordsController(recordsService)).build();
    }

    @Test
    void fullRequestReturns200WithAcceptRangesAndExactContentLength() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, data.length))
                .andExpect(content().contentType(VIDEO))
                .andExpect(content().bytes(data));
    }

    @Test
    void byteRangeReturnsExactSlice() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=0-99"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 0-99/" + data.length))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 100))
                .andExpect(content().bytes(Arrays.copyOfRange(data, 0, 100)));
    }

    @Test
    void openEndedRangeReturnsToEndOfFile() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=100-"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE,
                        "bytes 100-" + (data.length - 1) + "/" + data.length))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, data.length - 100))
                .andExpect(content().bytes(Arrays.copyOfRange(data, 100, data.length)));
    }

    @Test
    void suffixRangeReturnsLastBytes() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=-50"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE,
                        "bytes " + (data.length - 50) + "-" + (data.length - 1) + "/" + data.length))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 50))
                .andExpect(content().bytes(Arrays.copyOfRange(data, data.length - 50, data.length)));
    }

    @Test
    void remoteRangeReturnsExactSliceFromDriveFile() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.empty());
        when(recordsService.resolveDrivePath(FILENAME)).thenReturn(DRIVE_PATH);
        when(recordsService.readDriveFile(DRIVE_PATH)).thenReturn(data);

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=50-149"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 50-149/" + data.length))
                .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 100))
                .andExpect(content().bytes(Arrays.copyOfRange(data, 50, 150)));
    }

    @Test
    void invalidRangeReturns416NotServerError() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=abc"))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes */" + data.length));
    }

    @Test
    void unsatisfiableRangeBeyondEndReturns416NotServerError() throws Exception {
        when(recordsService.resolveLocalPath(FILENAME)).thenReturn(Optional.of(file));

        mockMvc.perform(get("/api/records/{filename}/stream", FILENAME)
                        .header(HttpHeaders.RANGE, "bytes=999999999-"))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes */" + data.length));
    }
}
