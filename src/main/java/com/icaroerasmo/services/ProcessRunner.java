package com.icaroerasmo.services;

import java.io.IOException;
import java.util.List;

/**
 * Runs a short-lived external command and returns its output: standard output with
 * standard error merged in, so reports written to stderr (ffmpeg's PSNR summary,
 * for instance) can be parsed by the caller.
 * <p>
 * Implementations must bound the execution with {@code timeoutMs} and destroy the
 * process when it expires, so a hung binary can never stall the caller. Failures,
 * timeouts and missing output are reported to the caller as exceptions or empty
 * output, never as a hang.
 */
public interface ProcessRunner {

    String run(List<String> command, long timeoutMs) throws IOException, InterruptedException;
}
