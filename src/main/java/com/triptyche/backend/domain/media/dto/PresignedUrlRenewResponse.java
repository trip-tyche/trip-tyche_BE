package com.triptyche.backend.domain.media.dto;

import com.triptyche.backend.domain.media.dto.PresignedUrlResponse.PresignedUrl;
import java.util.List;

/**
 * POST /v1/trips/{tripKey}/presigned-url/renew 응답.
 * presignedUrls[]는 presign 발급 응답과 같은 모양이다.
 */
public record PresignedUrlRenewResponse(
    List<PresignedUrl> presignedUrls,
    List<Skipped> skipped
) {

  public static final String NOT_FOUND = "NOT_FOUND";
  public static final String ALREADY_REGISTERED = "ALREADY_REGISTERED";

  /**
   * @param reason {@value #NOT_FOUND}(행 없음) 또는 {@value #ALREADY_REGISTERED}(이미 처리 요청됨)
   */
  public record Skipped(
      Long mediaFileId,
      String reason
  ) {

  }
}
