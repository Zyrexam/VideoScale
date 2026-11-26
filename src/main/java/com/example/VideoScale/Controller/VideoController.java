package com.example.VideoScale.Controller;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.UUID;

import com.example.VideoScale.constants.JobStatus;
import com.example.VideoScale.dto.VideoJobMessage;
import com.example.VideoScale.entity.VideoJob;
import com.example.VideoScale.repository.VideoJobRepository;
import com.example.VideoScale.service.KafkaProducerService;
import com.example.VideoScale.service.VideoProbeService;
import com.example.VideoScale.service.VideoStorageService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.example.VideoScale.dto.UploadResponse;

@RestController
@RequestMapping("/api/videos")
@ConditionalOnProperty(name = "videoscale.role", havingValue = "api", matchIfMissing = true)
public class VideoController {
    private final VideoStorageService storageService;
    private final KafkaProducerService kafkaProducerService;
    private final VideoJobRepository videoJobRepository;
    private final VideoProbeService probeService;
    private final MeterRegistry meterRegistry;
    private final String tempRoot;

    public VideoController(VideoStorageService storageService,
                           KafkaProducerService kafkaProducerService,
                           VideoJobRepository videoJobRepository,
                           VideoProbeService probeService,
                           MeterRegistry meterRegistry,
                           @Value("${videoscale.temp-dir}") String tempRoot) {
        this.storageService = storageService;
        this.kafkaProducerService = kafkaProducerService;
        this.videoJobRepository = videoJobRepository;
        this.probeService = probeService;
        this.meterRegistry = meterRegistry;
        this.tempRoot = tempRoot;
    }

    @PostMapping("/upload")
    public ResponseEntity<UploadResponse> uploadVideo(@RequestParam("video") MultipartFile file) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(new UploadResponse(null, "File is empty", "FAILED"));
        }

        String contentType = file.getContentType();
        if (contentType == null || !contentType.startsWith("video/")) {
            countRejected();
            return ResponseEntity.badRequest()
                    .body(new UploadResponse(null, "Only video files are allowed", "FAILED"));
        }

        // The bytes land on disk first so the probe can inspect them before anything
        // is stored or published. A non-video must not reach a worker slot.
        Path tempFile = null;
        try {
            tempFile = Paths.get(tempRoot, "upload-" + UUID.randomUUID());
            Files.createDirectories(tempFile.getParent());
            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, tempFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }

            try {
                probeService.validate(tempFile);
            } catch (VideoProbeService.InvalidVideoException invalid) {
                countRejected();
                return ResponseEntity.badRequest()
                        .body(new UploadResponse(null, invalid.getMessage(), "FAILED"));
            }

            String objectName;
            try (InputStream inputStream = Files.newInputStream(tempFile)) {
                objectName = storageService.storeVideo(inputStream, Files.size(tempFile),
                        contentType, file.getOriginalFilename());
            }

            String jobId = UUID.randomUUID().toString();

            VideoJob job = new VideoJob(jobId, objectName, "user-123", JobStatus.PENDING);
            videoJobRepository.save(job);

            VideoJobMessage message = new VideoJobMessage(jobId, objectName, "user-123");
            try {
                kafkaProducerService.sendJob(message);
            } catch (Exception publishEx) {
                job.setStatus(JobStatus.FAILED);
                job.setErrorMessage("Failed to queue job: " + publishEx.getMessage());
                job.setUpdatedAt(LocalDateTime.now());
                videoJobRepository.save(job);
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(new UploadResponse(jobId, "Failed: job could not be queued", "FAILED"));
            }

            return ResponseEntity.ok(new UploadResponse(
                    jobId,
                    "Video Uploaded. Processing Job Queued",
                    "PENDING"
            ));
        } catch (Exception e){
            return ResponseEntity.internalServerError().body(new UploadResponse(null, "Failed: " + e.getMessage(), "FAILED"));
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (Exception ignored) {
                    // Temp upload cleanup must not fail the request.
                }
            }
        }
    }

    private void countRejected() {
        Counter.builder("videoscale.uploads.rejected")
                .description("Uploads rejected before reaching a worker")
                .register(meterRegistry)
                .increment();
    }
}
