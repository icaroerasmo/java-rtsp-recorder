package com.icaroerasmo.services;

import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Default {@link ProcessRunner}: spawns the command with {@link ProcessBuilder},
 * drains the merged output on a virtual thread (so a chatty command can never fill
 * the pipe buffer and deadlock the timeout) and always destroys the process in the
 * end.
 * <p>
 * Standard error is merged into the returned text instead of being discarded:
 * ffmpeg writes diagnostic reports such as the PSNR summary on stderr, and callers
 * parse specific lines ({@code MD5=}, {@code average:}), so interleaved log lines
 * are harmless.
 */
@Log4j2
@Component
public class ExternalProcessRunner implements ProcessRunner {

    @Override
    public String run(List<String> command, long timeoutMs) throws IOException, InterruptedException {

        final Process process = new ProcessBuilder(command).
                redirectErrorStream(true).
                start();

        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final Thread drain = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                in.transferTo(output);
            } catch (IOException e) {
                log.debug("Process output stream closed before reading: {}", e.toString());
            }
        });

        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new IOException("Command timed out after " + timeoutMs + "ms: " + String.join(" ", command));
            }

            drain.join(timeoutMs);
            return output.toString(StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }
}
