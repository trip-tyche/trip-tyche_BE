package com.triptyche.backend.domain.media.dto;

import java.time.LocalDateTime;

/**
 * presign 중복 검사 후보(projection). 같은 여행에서 크기·촬영 시각이 요청 값 중 하나와 같은 등록 행.
 */
public interface DuplicateCandidateRow {

  Long getMediaFileId();

  Long getOriginalSize();

  LocalDateTime getRecordDate();
}
