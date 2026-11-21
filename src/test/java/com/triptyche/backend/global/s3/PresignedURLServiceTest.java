package com.triptyche.backend.global.s3;

import static org.assertj.core.api.Assertions.assertThat;

import com.triptyche.backend.global.s3.PresignedURLService.PresignedPut;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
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

  private static List<String> signedHeaders(String url) {
    String query = URI.create(url).getRawQuery();
    return Arrays.stream(query.split("&"))
            .filter(p -> p.startsWith("X-Amz-SignedHeaders="))
            .map(p -> URLDecoder.decode(p.substring("X-Amz-SignedHeaders=".length()), StandardCharsets.UTF_8))
            .flatMap(v -> Arrays.stream(v.split(";")))
            .toList();
  }

  @Test
  @DisplayName("URL에 키가 들어가고 expiresAt은 서명 시각 + TTL이다")
  void presign_expiresAtIsSigningTimePlusTtl() {
    Instant before = Instant.now();
    PresignedPut put = service.generatePresignedPutUrl(KEY, TTL, null, null);
    Instant after = Instant.now();

    assertThat(put.url()).contains("/test-bucket/" + KEY);
    assertThat(put.url()).contains("X-Amz-Expires=600");
    assertThat(put.expiresAt()).isBetween(before.plus(TTL), after.plus(TTL));
  }

  @Test
  @DisplayName("contentType·contentLength를 주면 X-Amz-SignedHeaders에 content-type·content-length가 들어간다")
  void presign_withTypeAndLength_signsBoth() {
    PresignedPut put = service.generatePresignedPutUrl(KEY, TTL, "image/jpeg", 1234L);

    // SDK 2.20.17도 boto3처럼 contentLength를 Content-Length 헤더로 마샬링해 서명한다.
    assertThat(signedHeaders(put.url())).containsExactlyInAnyOrder("host", "content-type", "content-length");
  }

  @Test
  @DisplayName("null인 값은 서명에서 빠진다(구 앱)")
  void presign_withoutTypeAndLength_signsHostOnly() {
    PresignedPut put = service.generatePresignedPutUrl(KEY, TTL, null, null);

    assertThat(signedHeaders(put.url())).containsExactly("host");
  }

  @Test
  @DisplayName("contentType만 주면 content-type만 서명된다")
  void presign_typeOnly_signsTypeOnly() {
    PresignedPut put = service.generatePresignedPutUrl(KEY, TTL, "image/heic", null);

    assertThat(signedHeaders(put.url())).containsExactlyInAnyOrder("host", "content-type");
  }
}
