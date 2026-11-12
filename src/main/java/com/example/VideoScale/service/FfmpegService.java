package com.example.VideoScale.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class FfmpegService {

    private static final Logger logger = LoggerFactory.getLogger(FfmpegService.class);

    private static final int TIMEOUT_MINUTES = 10;
    private static final int MAX_CAPTURED_ERROR_CHARS = 8192;

    private final List<String> inputProtocolArgs;

    public FfmpegService(
            @Value("${videoscale.ffmpeg.allowed-input-protocols:file,pipe}") String allowedInputProtocols) {
        // Uploaded bytes are untrusted input to a complex native parser. Without this,
        // FFmpeg honours http://, concat: and file:// references embedded in the upload,
        // turning the worker into an SSRF and local-file-read primitive.
        this.inputProtocolArgs = List.of("-protocol_whitelist", allowedInputProtocols);
    }

    public void transcodeVideo(Path inputPath, Path outputPath, String resolution)
            throws IOException, InterruptedException {

        List<String> cmd = new ArrayList<>(List.of(
                "ffmpeg",
                "-y",
                "-loglevel", "error",
                "-nostdin"));
        cmd.addAll(inputProtocolArgs);
        cmd.addAll(List.of(
                "-i", inputPath.toString(),
                "-vf", "scale=" + resolution,
                "-c:v", "libx264",
                "-preset", "fast",
                "-crf", "23",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                outputPath.toString()));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        // Redirect.DISCARD is portable. The previous `new File("NUL")` was the Windows
        // null device and made pb.start() throw on Linux, i.e. unrunnable in a container.
        pb.redirectInput(ProcessBuilder.Redirect.DISCARD);

        logger.info("Starting FFmpeg: {} -> {}", resolution, outputPath.getFileName());

        Process process = pb.start();

        // -loglevel error means FFmpeg writes to the pipe. If nobody drains it the OS
        // buffer fills, FFmpeg blocks on write, and waitFor() hangs forever.
        StringBuilder errorOutput = new StringBuilder();
        Thread outputReader = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (errorOutput.length() < MAX_CAPTURED_ERROR_CHARS) {
                        errorOutput.append(line).append('\n');
                    }
                }
            } catch (IOException e) {
                logger.debug("Error reading FFmpeg output", e);
            }
        });
        outputReader.setDaemon(true);
        outputReader.start();

        boolean finished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES);

        if (!finished) {
            process.destroyForcibly();
            throw new FfmpegException("FFmpeg timed out after " + TIMEOUT_MINUTES + " min");
        }

        int exitCode = process.exitValue();
        if (exitCode != 0) {
            String detail = firstLine(errorOutput.toString());
            logger.error("FFmpeg failed (exit {}) [{}]:\n{}", exitCode, resolution, errorOutput);
            throw new FfmpegException("FFmpeg exit " + exitCode + (detail.isEmpty() ? "" : ": " + detail));
        }

        if (!Files.exists(outputPath) || Files.size(outputPath) == 0) {
            throw new FfmpegException("FFmpeg produced no output for " + resolution);
        }

        logger.info("FFmpeg completed: {} ({} KB)", resolution, Files.size(outputPath) / 1024);
    }

    private static String firstLine(String text) {
        String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            return "";
        }
        int nl = trimmed.indexOf('\n');
        String first = nl < 0 ? trimmed : trimmed.substring(0, nl);
        return first.length() > 200 ? first.substring(0, 200) + "…" : first;
    }

    /** Any FFmpeg failure. Messages are deliberately short: they are persisted to
     *  video_jobs.error_message and surfaced to users through the status API. */
    public static class FfmpegException extends RuntimeException {
        public FfmpegException(String message) {
            super(message);
        }
    }
}