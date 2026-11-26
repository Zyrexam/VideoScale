package com.example.VideoScale.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Rejects payloads that are not actually video before they reach a worker.
 *
 * The API only knows the declared content type, so a file announcing {@code video/mp4}
 * that is not a video would otherwise be stored, published, and handed to a worker where
 * it fails — potentially after the full FFmpeg timeout — and burns a dead-letter retry
 * cycle before it is finally recorded as failed. Rejecting at the boundary costs
 * milliseconds instead of a worker slot.
 */
@Service
public class VideoProbeService {

    private static final Logger logger = LoggerFactory.getLogger(VideoProbeService.class);

    private static final int TIMEOUT_SECONDS = 15;
    private static final int MAX_CAPTURED_ERROR_CHARS = 4096;

    private final List<String> inputProtocolArgs;

    public VideoProbeService(
            @Value("${videoscale.ffmpeg.allowed-input-protocols:file,pipe}") String allowedInputProtocols) {
        // The probe reads untrusted bytes with the same parser surface as the encoder,
        // so it gets the same protocol allowlist.
        this.inputProtocolArgs = List.of("-protocol_whitelist", allowedInputProtocols);
    }

    /**
     * @throws InvalidVideoException when the file has no decodable video stream.
     */
    public void validate(Path file) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of(
                "ffprobe",
                "-v", "error"));
        cmd.addAll(inputProtocolArgs);
        cmd.addAll(List.of(
                "-select_streams", "v:0",
                "-show_entries", "stream=codec_type",
                "-of", "csv=p=0",
                file.toString()));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        // Empty stdin, portably. Redirect.DISCARD is an output-only redirect whose type
        // is WRITE, so redirectInput rejects it; Redirect.from(new File("NUL")) is a
        // Windows-only null device that breaks on Linux. An explicit pipe closed after
        // start() is EOF on stdin everywhere.
        pb.redirectInput(ProcessBuilder.Redirect.PIPE);

        Process process = pb.start();
        process.getOutputStream().close(); // child stdin == EOF

        // Drain on a separate thread. Reading to EOF inline before waitFor() would block
        // forever on a hung ffprobe, so the timeout below would never be reached.
        StringBuilder output = new StringBuilder();
        Thread outputReader = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (output.length() < MAX_CAPTURED_ERROR_CHARS) {
                        output.append(line).append('\n');
                    }
                }
            } catch (IOException e) {
                logger.debug("Error reading ffprobe output", e);
            }
        });
        outputReader.setDaemon(true);
        outputReader.start();

        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new InvalidVideoException("Could not read the uploaded file within " + TIMEOUT_SECONDS + "s");
        }

        // The process is gone; wait for the drain thread so the stream list is complete
        // before deciding whether a video stream was found.
        outputReader.join();

        if (process.exitValue() != 0) {
            throw new InvalidVideoException("File is not a readable video");
        }

        // ffprobe prints the selected stream's codec_type, or nothing when the file
        // carries no video stream at all.
        if (!output.toString().contains("video")) {
            throw new InvalidVideoException("File does not contain a video stream");
        }

        logger.debug("Probe accepted: {}", file.getFileName());
    }

    /** The upload is not a video the pipeline can process. */
    public static class InvalidVideoException extends RuntimeException {
        public InvalidVideoException(String message) {
            super(message);
        }
    }
}
