package com.triptyche.backend.domain.media.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;

public record PresignedUrlCreateRequest(
        @NotEmpty(message = "파일 목록은 비어있을 수 없습니다.")
        @Size(max = 500, message = "한 번에 최대 500개까지 요청할 수 있습니다.")
        List<@Valid FileInfo> files
) {

  /**
   * @param contentType 선택. 예: image/jpeg. 허용 형식이 아니거나 비어 있으면 확장자로 정한다.
   * @param size        선택. 바이트. 있으면 서명에 묶는다.
   */
  public record FileInfo(
          @NotBlank(message = "파일명은 필수입니다.")
          @Size(max = 255, message = "파일명은 255자 이하여야 합니다.")
          String fileName,
          String contentType,
          @Positive(message = "파일 크기는 0보다 커야 합니다.")
          Long size
  ) {

  }

}
