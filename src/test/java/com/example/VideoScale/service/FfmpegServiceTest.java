package com.example.VideoScale.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The FFmpeg argument list is a measured, load-bearing configuration: the filter graph
 * order and the thread bound are the benchmarked win. These tests assert the properties
 * the benchmark proved, not a brittle literal string.
 */
class FfmpegServiceTest {

    private final FfmpegService service =
            new FfmpegService("file,pipe", 4, new SimpleMeterRegistry());

    @Test
    void buildsSingleDecodeWithScaleThenSplitAndBoundedThreads() {
        List<String> cmd = service.buildCommand(
                Path.of("in.mp4"), Path.of("out720.mp4"), Path.of("out360.mp4"));

        // One decode, not one per rendition.
        assertThat(cmd.stream().filter("-i"::equals)).hasSize(1);

        // Existing security controls survive the optimization.
        assertThat(cmd).containsSequence("-protocol_whitelist", "file,pipe");
        assertThat(cmd).doesNotContain("sh", "-c", "cmd.exe");

        // Scale to the largest rendition before splitting, so the 360p branch scales
        // from 720p frames rather than full-resolution source frames.
        String graph = cmd.get(cmd.indexOf("-filter_complex") + 1);
        assertThat(graph.indexOf("scale=-2:720")).isLessThan(graph.indexOf("split=2"));
        assertThat(graph.indexOf("split=2")).isLessThan(graph.indexOf("scale=-2:360"));

        assertThat(cmd).containsSequence("-threads", "4");

        // Both renditions, each mapped from its split output and keeping audio.
        assertThat(cmd).containsSequence("-map", "[v720]", "-map", "0:a");
        assertThat(cmd).containsSequence("-map", "[v360]", "-map", "0:a");
        assertThat(cmd).contains("out720.mp4", "out360.mp4");
        assertThat(cmd.indexOf("out720.mp4")).isLessThan(cmd.indexOf("out360.mp4"));
    }

    @Test
    void threadBoundIsConfigurable() {
        List<String> cmd = new FfmpegService("file,pipe", 2, new SimpleMeterRegistry())
                .buildCommand(Path.of("in.mp4"), Path.of("o720.mp4"), Path.of("o360.mp4"));

        assertThat(cmd).containsSequence("-threads", "2");
    }
}
