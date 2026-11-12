package com.example.VideoScale.service;

import com.example.VideoScale.constants.JobStatus;
import com.example.VideoScale.dto.VideoJobMessage;
import com.example.VideoScale.entity.VideoJob;
import com.example.VideoScale.repository.VideoJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

@Service
@ConditionalOnProperty(name = "videoscale.role", havingValue = "worker")
public class VideoConsumerService {

    private static final Logger logger = LoggerFactory.getLogger(VideoConsumerService.class);

    private final VideoStorageService storageService;
    private final FfmpegService ffmpegService;
    private final VideoJobRepository jobRepository;
    private final String tempRoot;

    public VideoConsumerService(VideoStorageService storageService,
                                FfmpegService ffmpegService,
                                VideoJobRepository jobRepository,
                                @Value("${videoscale.temp-dir}") String tempRoot) {
        this.storageService = storageService;
        this.ffmpegService = ffmpegService;
        this.jobRepository = jobRepository;
        this.tempRoot = tempRoot;
    }

    @KafkaListener(
            topics = "${spring.kafka.topic.video-processing}",
            groupId = "${spring.kafka.consumer.group-id}",
            ackMode = "MANUAL"
    )
    @Transactional
    public void consume(VideoJobMessage message, Acknowledgment acknowledgment) {
        String jobId = message.getJobId();

        // Declared outside try so finally can reach them
        Path tempDir = null;
        Path inputPath = null;
        Path output720p = null;
        Path output360p = null;

        try {
            logger.info("Starting job: {}", jobId);

            // 1. Update status to PROCESSING
            updateJobStatus(jobId, JobStatus.PROCESSING, null);

            // 2. Download from MinIO
            String objectName = message.getObjectName();
            tempDir = Paths.get(tempRoot, jobId);
            Files.createDirectories(tempDir);
            inputPath = tempDir.resolve(objectName);

            logger.info("Downloading: {}", objectName);
            storageService.downloadVideo(objectName, inputPath);

            // 3. Transcode
            output720p = tempDir.resolve("output_720p.mp4");
            output360p = tempDir.resolve("output_360p.mp4");

            logger.info("Transcoding to 720p");
            ffmpegService.transcodeVideo(inputPath, output720p, "1280:720");

            logger.info("Transcoding to 360p");
            ffmpegService.transcodeVideo(inputPath, output360p, "640:360");

            // 4. Upload to MinIO
            String upload720p = "processed/" + jobId + "/720p.mp4";
            String upload360p = "processed/" + jobId + "/360p.mp4";

            storageService.uploadFile(output720p, upload720p);
            storageService.uploadFile(output360p, upload360p);

            // 5. Update status to COMPLETED
            updateJobStatus(jobId, JobStatus.COMPLETED, null);

            // 6. Acknowledge Kafka
            acknowledgment.acknowledge();
            logger.info("Job completed: {}", jobId);

        } catch (Exception e) {
            logger.error("Job failed: {}", jobId, e);

            // Update status to FAILED with error message
            updateJobStatus(jobId, JobStatus.FAILED, e.getMessage());

            // Don't acknowledge → Kafka will retry
            // We should add retry limits later
        } finally {
            // Cleanup temp files on success AND failure — never let a
            // cleanup failure mask the real outcome or skip the ack
            for (Path p : new Path[]{inputPath, output720p, output360p, tempDir}) {
                if (p == null) continue;
                try {
                    Files.deleteIfExists(p);
                } catch (Exception cleanupEx) {
                    logger.warn("Temp cleanup failed for job: {} ({})", jobId, cleanupEx);
                }
            }
        }
    }

    private void updateJobStatus(String jobId, String status, String errorMessage) {
        VideoJob job = jobRepository.findByJobId(jobId)
                .orElseThrow(() -> new RuntimeException("Job not found: " + jobId));

        job.setStatus(status);
        job.setUpdatedAt(java.time.LocalDateTime.now());

        if (errorMessage != null) {
            job.setErrorMessage(errorMessage);
        }

        jobRepository.save(job);
    }
}
