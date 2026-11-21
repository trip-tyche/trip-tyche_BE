package com.triptyche.backend.domain.media.dto;

import java.time.LocalDateTime;

/**
 * 사용자 통계 집계용 미디어 행(projection). 엔티티 대신 집계에 필요한 컬럼만 읽는다.
 */
public record MediaStatRow(
        Long tripId,
        LocalDateTime recordDate,
        Double latitude,
        Double longitude
) {

}
