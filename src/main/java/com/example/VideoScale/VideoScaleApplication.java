package com.example.VideoScale;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

@SpringBootApplication
public class VideoScaleApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(VideoScaleApplication.class);

        // The worker only consumes from Kafka and serves no HTTP endpoints. Booting Tomcat
        // for it collided with the API on :8080 and ran a servlet container nobody talks
        // to. This has to happen before run(), because deduceWebApplicationType() has
        // already executed by the time any bean exists.
        if (Arrays.stream(args).anyMatch(a -> a.startsWith("--videoscale.role=worker"))) {
            app.setWebApplicationType(WebApplicationType.NONE);
        }

        app.run(args);
    }
}