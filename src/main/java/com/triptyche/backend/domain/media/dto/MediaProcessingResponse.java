package com.triptyche.backend.domain.media.dto;

import java.util.List;

/**
 * status는 ProcessingStatus.name() 또는 응답 표현용 문자열이다.
 * 표현용 값: {@value #NOT_FOUND_STATUS}, {@link UploadStatusResponse#LEGACY_STATUS}.
 */
public record MediaProcessingResponse(List<Item> items) {

  /** 요청한 id의 행이 DB에 없다(고아 정리로 삭제 등). currentUrl·finalUrl은 null. */
  public static final String NOT_FOUND_STATUS = "NOT_FOUND";

  public record Item(
      Long mediaFileId,
      String currentUrl,
      String finalUrl,
      String status
  ) {}
}
