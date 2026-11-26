package com.example.VideoScale.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VideoProbeServiceTest {

    private final VideoProbeService probe = new VideoProbeService("file,pipe");

    @Test
    void rejectsBytesThatAreNotVideo(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("fake.mp4");
        Files.writeString(fake, "this is not a video");

        assertThatThrownBy(() -> probe.validate(fake))
                .isInstanceOf(VideoProbeService.InvalidVideoException.class);
    }

    @Test
    void acceptsARealVideo(@TempDir Path dir) throws Exception {
        Path video = dir.resolve("real.mp4");
        Process generator = new ProcessBuilder(
                "ffmpeg", "-y", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=10:duration=1",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", video.toString()).start();

        assertThat(generator.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(generator.exitValue()).isZero();

        assertThatCode(() -> probe.validate(video)).doesNotThrowAnyException();
    }
}
