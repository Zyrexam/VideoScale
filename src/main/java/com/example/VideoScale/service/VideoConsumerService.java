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
import org.springframework.stereotype.Service;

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

    /**
     * RECORD ack (not MANUAL) and no method-level {@code @Transactional}.
     *
     * The previous combination was actively wrong: @Transactional held a Postgres
     * connection for the whole multi-minute transcode, and acknowledge() ran inside that
     * transaction, so a commit failure left the offset committed but the status stale —
     * a job that nothing would ever retry.
     *
     * Retries and the dead-letter topic are handled by DefaultErrorHandler in
     * KafkaConsumerConfig, which only engages because this method rethrows on failure.
     */
    @KafkaListener(
            topics = "${spring.kafka.topic.video-processing}",
            groupId = "${spring.kafka.consumer.group-id}",
            ackMode = "RECORD"
    )
    public void consume(VideoJobMessage message) throws Exception {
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

            // 3. Transcode. -2 computes the width from the source aspect ratio and keeps
            //    it even, which libx264/yuv420p requires. Fixed WxH distorted portrait video.
            output720p = tempDir.resolve("output_720p.mp4");
            output360p = tempDir.resolve("output_360p.mp4");

            logger.info("Transcoding to 720p");
            ffmpegService.transcodeVideo(inputPath, output720p, "-2:720");

            logger.info("Transcoding to 360p");
            ffmpegService.transcodeVideo(inputPath, output360p, "-2:360");

            // 4. Upload to MinIO
            storageService.uploadFile(output720p, "processed/" + jobId + "/720p.mp4");
            storageService.uploadFile(output360p, "processed/" + jobId + "/360p.mp4");

            // 5. Update status to COMPLETED
            updateJobStatus(jobId, JobStatus.COMPLETED, null);
            logger.info("Job completed: {}", jobId);

        } catch (Exception e) {
            logger.error("Job failed (attempt handled by DefaultErrorHandler): {}", jobId, e);

            // Persist the reason first — this is what makes the failure visible to the user
            // rather than silently retrying forever.
            try {
                updateJobStatus(jobId, JobStatus.FAILED, e.getMessage());
            } catch (Exception persistEx) {
                logger.error("Could not persist FAILED status for job {}", jobId, persistEx);
            }

            // Rethrow so DefaultErrorHandler can apply backoff and, once attempts are
            // exhausted, route the record to the DLT. Swallowing here would silently
            // disable the entire retry subsystem.
            throw e;

        } finally {
            // Cleanup temp files on success AND failure — never let a cleanup failure
            // mask the real outcome or skip the offset commit.
            for (Path p : new Path[]{inputPath, output720p, output360p, tempDir}) {
                if (p == null) continue;
                try {
                    Files.deleteIfExists(p);
                } catch (Exception cleanupEx) {
                    logger.warn("Temp cleanup failed for job: {} ({})", jobId, cleanupEx.toString());
                }
            }
        }
    }

    private void updateJobStatus(String jobId, String status, String errorMessage) {
        VideoJob job = jobRepository.findByJobId(jobId)
                .orElseThrow(() -> new IllegalStateException("Job not found: " + jobId));

        job.setStatus(status);
        job.setUpdatedAt(java.time.LocalDateTime.now());

        if (errorMessage != null) {
            job.setErrorMessage(truncate(errorMessage));
        }

        jobRepository.save(job);
    }

    private static String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= 900 ? message : message.substring(0, 900) + "…";
    }
}