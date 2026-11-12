package com.example.VideoScale.config;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MinioConfig {

    @Value("${minio.endpoint}") private String endpoint;
    @Value("${minio.access-key}") private String accessKey;
    @Value("${minio.secret-key}") private String secretKey;
    @Value("${minio.bucket-name}") private String bucketName;

    @Bean
    public MinioClient minioClient() throws Exception {
        MinioClient client = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();

        // API and worker now start as two independent processes, so both may race to
        // create the bucket. Losing that race is fine as long as the bucket ends up there.
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucketName).build())) {
            try {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucketName).build());
            } catch (Exception e) {
                if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucketName).build())) {
                    throw e;
                }
            }
        }

        // ponytail: no versioning/lifecycle yet — originals are retained forever.
        // Add a retention rule here if retention ever matters.
        return client;
    }
}