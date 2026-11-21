package com.triptyche.backend.domain.media.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param items 구 앱은 한 번에 모두 보내므로 상한은 앱 최대 업로드 수(300)보다 크게 잡는다.
 */
public record MediaProcessingRequest(
    @NotEmpty
    @Size(max = 500)
    List<Item> items
) {
  public record Item(
      Long mediaFileId,
      String recordDate,
      Double latitude,
      Double longitude
  ) {}
}
