package com.triptyche.backend.domain.media.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record PresignedUrlRenewRequest(
        @NotEmpty(message = "미디어 ID 목록은 비어있을 수 없습니다.")
        @Size(max = 500, message = "한 번에 최대 500개까지 요청할 수 있습니다.")
        List<@NotNull Long> mediaFileIds
) {

}
