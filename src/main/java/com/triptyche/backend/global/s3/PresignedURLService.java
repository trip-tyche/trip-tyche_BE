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

  /**
   * contentType·contentLength를 서명에 묶는다. 업로드하는 쪽은 같은 Content-Type·Content-Length로 PUT해야 하고,
   * 다르면 403이다. null인 값은 서명에서 빠진다(구 앱·이전 업로드 행).
   */
  public PresignedPut generatePresignedPutUrl(String key, Duration duration, String contentType, Long contentLength) {
    PutObjectRequest putObjectRequest = PutObjectRequest.builder()
            .bucket(bucketName)
            .key(key)
            .contentType(contentType)
            .contentLength(contentLength)
            .build();

    PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
            .signatureDuration(duration)
            .putObjectRequest(putObjectRequest)
            .build();

    PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
    return new PresignedPut(presigned.url().toString(), presigned.expiration());
  }
}
