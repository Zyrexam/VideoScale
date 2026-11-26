package com.example.VideoScale.service;

import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.UploadObjectArgs;
import io.minio.http.Method;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

@Service
public class VideoStorageService {

    private final MinioClient minioClient;
    private final String bucketName;

    public VideoStorageService(MinioClient minioClient,
                               @Value("${minio.bucket-name}") String bucketName) {
        this.minioClient = minioClient;
        this.bucketName = bucketName;
    }

    public String storeVideo(MultipartFile file) throws Exception {
        return storeVideo(file.getInputStream(), file.getSize(), file.getContentType(),
                file.getOriginalFilename());
    }

    /**
     * Stores an upload under a server-generated key.
     *
     * The key is generated server-side: a client-supplied filename never reaches the
     * object path, so a name like "../../etc/passwd" cannot influence the stored
     * location.
     */
    public String storeVideo(InputStream inputStream, long size, String contentType,
                             String originalFileName) throws Exception {
        String extension = "";

        if (originalFileName != null && originalFileName.contains(".")) {
            extension = originalFileName.substring(originalFileName.lastIndexOf("."));
        }

        String objectName = UUID.randomUUID().toString() + extension;

        try (InputStream stream = inputStream) {
            minioClient.putObject(
                    PutObjectArgs.builder()
                            .bucket(bucketName)
                            .object(objectName)
                            .stream(stream, size, -1)
                            .contentType(contentType)
                            .build()
            );
        }

        return objectName;
    }

    public Path downloadVideo(String objectName, Path targetPath) throws Exception {
        try (InputStream inputStream = minioClient.getObject(
                GetObjectArgs.builder()
                        .bucket(bucketName)
                        .object(objectName)
                        .build()
        )) {
            Files.copy(inputStream, targetPath, StandardCopyOption.REPLACE_EXISTING);
            return targetPath;
        }
    }

    public void uploadFile(Path filePath, String objectName) throws Exception {
        minioClient.uploadObject(
                UploadObjectArgs.builder()
                        .bucket(bucketName)
                        .object(objectName)
                        .filename(filePath.toString())
                        .contentType("video/mp4")
                        .build()
        );
    }

    /**
     * Time-limited direct download URL. Keeps video bytes off the API entirely — without
     * this there is no HTTP path to a processed video at all, so the service never
     * actually delivers its own output.
     */
    public String presignedDownloadUrl(String objectName, int expirySeconds) throws Exception {
        return minioClient.getPresignedObjectUrl(
                GetPresignedObjectUrlArgs.builder()
                        .method(Method.GET)
                        .bucket(bucketName)
                        .object(objectName)
                        .expiry(expirySeconds)
                        .build()
        );
    }

    public String processedObjectName(String jobId, String resolution) {
        return "processed/" + jobId + "/" + resolution + ".mp4";
    }
}