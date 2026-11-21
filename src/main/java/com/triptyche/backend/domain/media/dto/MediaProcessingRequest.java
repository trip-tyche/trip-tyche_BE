package com.triptyche.backend.domain.media.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param items 구 앱은 한 번에 모두 보내므로 상한은 앱 최대 업로드 수(300)보다 크게 잡는다.
 */
public record MediaProcessingRequest(
    @NotEmpty
    @Size(max = 500)
    List<@Valid Item> items
) {
  /**
   * recordDate·위도·경도가 비거나 형식이 틀리면 거부하지 않고 "날짜 없음"·"위치 없음"으로 저장한다.
   */
  public record Item(
      @NotNull Long mediaFileId,
      String recordDate,
      Double latitude,
      Double longitude
  ) {}
}
