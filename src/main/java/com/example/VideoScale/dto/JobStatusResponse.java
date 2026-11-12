package com.example.VideoScale.dto;

import com.example.VideoScale.entity.VideoJob;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * Explicit response contract for the status endpoint.
 *
 * Replaces the ad-hoc HashMap, which had no compile-time contract and silently produced
 * no schema for API consumers. NON_NULL keeps the previous behaviour of omitting
 * errorMessage when there is no error — now as a stated decision rather than an accident.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record JobStatusResponse(
        String jobId,
        String status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        String errorMessage
) {
    public static JobStatusResponse from(VideoJob job) {
        return new JobStatusResponse(
                job.getJobId(),
                job.getStatus(),
                job.getCreatedAt(),
                job.getUpdatedAt(),
                job.getErrorMessage());
    }
}