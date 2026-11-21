package com.triptyche.backend.global.s3;

import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

@Service
@RequiredArgsConstructor
public class PresignedURLService {

  private final S3Presigner s3Presigner;
  private final String bucketName;

  /**
   * @param url       presigned PUT URL
   * @param expiresAt URL 만료 시각(서명 시각 + TTL)
   */
  public record PresignedPut(String url, Instant expiresAt) {

  }

  public PresignedPut generatePresignedPutUrl(String key, Duration duration) {
    PutObjectRequest putObjectRequest = PutObjectRequest.builder()
            .bucket(bucketName)
            .key(key)
            .build();

    PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
            .signatureDuration(duration)
            .putObjectRequest(putObjectRequest)
            .build();

    PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
    return new PresignedPut(presigned.url().toString(), presigned.expiration());
  }
}
