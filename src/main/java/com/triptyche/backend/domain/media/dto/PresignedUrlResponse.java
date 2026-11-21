package com.triptyche.backend.domain.media.dto;

import java.util.List;

public record PresignedUrlResponse(
    List<PresignedUrl> presignedUrls
) {

  /**
   * 중복 항목(duplicate=true)은 행을 만들지 않고 서명도 하지 않으므로 duplicateOfMediaFileId 외의 값이 null이다.
   */
  public record PresignedUrl(
      Long mediaFileId,
      String fileKey,
      String tempKey,
      String finalKey,
      String presignedPutUrl,
      String expiresAt,
      String contentType,
      Boolean duplicate,
      Long duplicateOfMediaFileId
  ) {

    public static PresignedUrl duplicateOf(Long existingMediaFileId) {
      return new PresignedUrl(null, null, null, null, null, null, null, true, existingMediaFileId);
    }
  }
}
