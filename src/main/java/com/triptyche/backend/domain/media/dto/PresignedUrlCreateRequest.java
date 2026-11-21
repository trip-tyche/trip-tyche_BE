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
        List<@Valid FileInfo> files,
        // 선택. true면 중복 검사 없이 전부 발급한다("그래도 올리기"). 없으면 false.
        boolean allowDuplicates
) {

  /**
   * @param contentType 선택. 예: image/jpeg. 허용 형식이 아니거나 비어 있으면 확장자로 정한다.
   *                    size도 contentType도 없는 요청(구 앱)은 contentType을 서명하지 않는다.
   * @param size        선택. 바이트. 있으면 서명에 묶는다.
   * @param recordDate  선택. EXIF DateTimeOriginal(yyyy-MM-dd HH:mm:ss 또는 yyyy-MM-dd'T'HH:mm:ss).
   *                    size와 함께 있을 때만 중복 검사에 쓴다. 파싱에 실패하면 값 없음으로 본다.
   */
  public record FileInfo(
          @NotBlank(message = "파일명은 필수입니다.")
          @Size(max = 255, message = "파일명은 255자 이하여야 합니다.")
          String fileName,
          String contentType,
          @Positive(message = "파일 크기는 0보다 커야 합니다.")
          Long size,
          String recordDate
  ) {

  }

}
