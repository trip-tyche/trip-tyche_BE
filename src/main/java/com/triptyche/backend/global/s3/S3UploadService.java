package com.triptyche.backend.global.s3;

import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Service
@RequiredArgsConstructor
@Slf4j
public class S3UploadService {

  private final S3Client s3Client;
  private final String bucketName;

  public void deleteFiles(List<String> mediaKeys) {
    try {
      List<ObjectIdentifier> objects = mediaKeys.stream()
              .map(key -> ObjectIdentifier.builder().key(key).build())
              .toList();

      DeleteObjectsRequest request = DeleteObjectsRequest.builder()
              .bucket(bucketName)
              .delete(Delete.builder().objects(objects).build())
              .build();

      DeleteObjectsResponse response = s3Client.deleteObjects(request);
      if (!response.errors().isEmpty()) {
        response.errors().forEach(err ->
                log.error("S3 파일 부분 삭제 실패 — key={}, code={}, message={}",
                        err.key(), err.code(), err.message()));
      }
    } catch (S3Exception e) {
      log.error("S3에서 파일 삭제에 실패했습니다: {}", e.getMessage());
      throw new CustomException(ResultCode.FILE_DELETE_FAILED, e);
    }
  }

  /**
   * HeadObject로 객체가 있는지 확인한다. 404만 "없음"으로 본다.
   * 그 밖의 오류는 원본이 없다고 단정할 수 없으므로 던진다.
   */
  public boolean exists(String key) {
    try {
      s3Client.headObject(HeadObjectRequest.builder().bucket(bucketName).key(key).build());
      return true;
    } catch (S3Exception e) {
      if (e.statusCode() == 404) {
        return false;
      }
      log.error("S3 객체 확인 실패 — key={}, status={}, message={}", key, e.statusCode(), e.getMessage());
      throw new CustomException(ResultCode.FILE_PROCESSING_ERROR, e);
    }
  }
}
