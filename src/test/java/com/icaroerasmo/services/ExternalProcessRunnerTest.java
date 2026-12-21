package com.icaroerasmo.services;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalProcessRunnerTest {

    private final ExternalProcessRunner runner = new ExternalProcessRunner();

    @Test
    void returnsStandardOutputOfTheCommand() throws Exception {
        String output = runner.run(List.of("echo", "MD5=abc123"), 5000);

        assertEquals("MD5=abc123" + System.lineSeparator(), output);
    }

    @Test
    void commandExceedingTheTimeoutIsDestroyedAndReported() {
        long startedAt = System.currentTimeMillis();

        IOException error = assertThrows(IOException.class,
                () -> runner.run(List.of("sleep", "30"), 300));

        long elapsed = System.currentTimeMillis() - startedAt;

        assertTrue(error.getMessage().contains("timed out"), error.getMessage());
        assertTrue(elapsed < 10_000, "runner must not wait for the whole command: " + elapsed + "ms");
    }

    @Test
    void missingBinaryIsReportedAsIoException() {
        assertThrows(IOException.class,
                () -> runner.run(List.of("/nonexistent/binary-for-test"), 1000));
    }
}
