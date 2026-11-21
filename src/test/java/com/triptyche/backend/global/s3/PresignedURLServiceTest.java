package com.triptyche.backend.global.s3;

import static org.assertj.core.api.Assertions.assertThat;

import com.triptyche.backend.global.s3.PresignedURLService.PresignedPut;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * 더미 자격 증명으로 실제 서명을 만들어 URL을 검사한다. 서명은 로컬 계산이라 네트워크 호출이 없다.
 */
class PresignedURLServiceTest {

  private static final Duration TTL = Duration.ofMinutes(10);
  private static final String KEY = "temp/42/0b5e.jpg";

  private S3Presigner presigner;
  private PresignedURLService service;

  @BeforeEach
  void setUp() {
    // 운영 S3Config와 같은 구성(엔드포인트 지정 + path-style).
    presigner = S3Presigner.builder()
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIDEXAMPLE", "secret")))
            .region(Region.of("ap-chuncheon-1"))
            .endpointOverride(URI.create("https://example.compat.objectstorage.ap-chuncheon-1.oraclecloud.com"))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .build();
    service = new PresignedURLService(presigner, "test-bucket");
  }

  @AfterEach
  void tearDown() {
    presigner.close();
  }

  @Test
  @DisplayName("URL에 키가 들어가고 expiresAt은 서명 시각 + TTL이다")
  void presign_expiresAtIsSigningTimePlusTtl() {
    Instant before = Instant.now();
    PresignedPut put = service.generatePresignedPutUrl(KEY, TTL);
    Instant after = Instant.now();

    assertThat(put.url()).contains("/test-bucket/" + KEY);
    assertThat(put.url()).contains("X-Amz-Expires=600");
    assertThat(put.expiresAt()).isBetween(before.plus(TTL), after.plus(TTL));
  }
}
