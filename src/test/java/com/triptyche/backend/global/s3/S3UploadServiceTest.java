package com.triptyche.backend.global.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

class S3UploadServiceTest {

  private static final String BUCKET = "test-bucket";

  private S3Client s3Client;
  private S3UploadService s3UploadService;

  @BeforeEach
  void setUp() {
    s3Client = mock(S3Client.class);
    s3UploadService = new S3UploadService(s3Client, BUCKET);
  }

  @Test
  @DisplayName("exists: HeadObject 성공 → true, 버킷·키를 그대로 묻는다")
  void exists_found() {
    given(s3Client.headObject(any(HeadObjectRequest.class))).willReturn(HeadObjectResponse.builder().build());

    assertThat(s3UploadService.exists("temp/42/a.jpg")).isTrue();

    ArgumentCaptor<HeadObjectRequest> captor = ArgumentCaptor.forClass(HeadObjectRequest.class);
    verify(s3Client).headObject(captor.capture());
    assertThat(captor.getValue().bucket()).isEqualTo(BUCKET);
    assertThat(captor.getValue().key()).isEqualTo("temp/42/a.jpg");
  }

  @Test
  @DisplayName("exists: 404 → false")
  void exists_notFound() {
    given(s3Client.headObject(any(HeadObjectRequest.class)))
        .willThrow(NoSuchKeyException.builder().statusCode(404).build());

    assertThat(s3UploadService.exists("temp/42/missing.jpg")).isFalse();
  }

  @Test
  @DisplayName("exists: 404가 아닌 오류 → 원본이 없다고 단정하지 않고 예외")
  void exists_otherError_throws() {
    given(s3Client.headObject(any(HeadObjectRequest.class)))
        .willThrow(S3Exception.builder().statusCode(403).message("denied").build());

    assertThatThrownBy(() -> s3UploadService.exists("temp/42/a.jpg"))
        .isInstanceOf(CustomException.class)
        .extracting(e -> ((CustomException) e).getResultCode())
        .isEqualTo(ResultCode.FILE_PROCESSING_ERROR);
  }
}
