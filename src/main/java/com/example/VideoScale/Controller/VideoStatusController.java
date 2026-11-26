package com.example.VideoScale.Controller;

import com.example.VideoScale.constants.JobStatus;
import com.example.VideoScale.dto.JobStatusResponse;
import com.example.VideoScale.entity.VideoJob;
import com.example.VideoScale.repository.VideoJobRepository;
import com.example.VideoScale.service.VideoStorageService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.Set;

@RestController
@RequestMapping("/api/videos")
@ConditionalOnProperty(name = "videoscale.role", havingValue = "api", matchIfMissing = true)
public class VideoStatusController {

    private static final Set<String> RENDITIONS = Set.of("720p", "360p");

    private final VideoJobRepository jobRepository;
    private final VideoStorageService storageService;

    public VideoStatusController(VideoJobRepository jobRepository,
                                 VideoStorageService storageService) {
        this.jobRepository = jobRepository;
        this.storageService = storageService;
    }

    @GetMapping("/status/{jobId}")
    public ResponseEntity<JobStatusResponse> getStatus(@PathVariable String jobId) {
        return jobRepository.findByJobId(jobId)
                .map(JobStatusResponse::from)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Redirects to a short-lived MinIO presigned URL. Video bytes never transit the API,
     * and the client gets a real, expiring, direct download.
     */
    @GetMapping("/{jobId}/download/{resolution}")
    public ResponseEntity<Void> download(@PathVariable String jobId, @PathVariable String resolution) {
        // Allowlist rather than string-concatenating user input into an object key.
        if (!RENDITIONS.contains(resolution)) {
            return ResponseEntity.badRequest().build();
        }

        VideoJob job = jobRepository.findByJobId(jobId).orElse(null);
        if (job == null) {
            return ResponseEntity.notFound().build();
        }
        if (!JobStatus.COMPLETED.equals(job.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .build();
        }

        String objectName = storageService.processedObjectName(jobId, resolution);
        try {
            String url = storageService.presignedDownloadUrl(objectName, 3600);
            return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).build();
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }
}