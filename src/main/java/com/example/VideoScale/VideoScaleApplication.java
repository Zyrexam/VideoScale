package com.example.VideoScale;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;
import java.util.Map;

@SpringBootApplication
public class VideoScaleApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(VideoScaleApplication.class);

        // The worker only consumes from Kafka and serves no API endpoints, but it does
        // need an HTTP endpoint so Prometheus can scrape its transcode metrics. It gets
        // its own port instead of the API's :8080, so the two never collide when both
        // run on one host.
        //
        // A default property is used rather than a hardcoded server.port so an explicit
        // --server.port still wins.
        if (isWorker(args)) {
            app.setDefaultProperties(Map.of("server.port", "8081"));
        }

        app.run(args);
    }

    private static boolean isWorker(String[] args) {
        return Arrays.stream(args).anyMatch(a -> a.startsWith("--videoscale.role=worker"));
    }
}
