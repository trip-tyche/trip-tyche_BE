package com.triptyche.backend.domain.media.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param mediaFileIds 원본 확인(HEAD)이 건당 네트워크 호출이라 상한을 100으로 둔다.
 */
public record MediaReprocessRequest(
    @NotEmpty
    @Size(max = 100)
    List<@NotNull Long> mediaFileIds
) {}
