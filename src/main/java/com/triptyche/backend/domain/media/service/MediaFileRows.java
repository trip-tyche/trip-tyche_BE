package com.triptyche.backend.domain.media.service;

import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 클라이언트가 보낸 mediaFileId 목록으로 읽은 행의 공통 규칙.
 * 처리 요청·재처리·재서명·일괄 수정·삭제·위치 수정이 같이 쓴다. 여행 접근 권한은 여행 단위로만 검사되므로,
 * 행이 그 여행 소속인지는 반드시 여기서 확인한다.
 */
final class MediaFileRows {

  private MediaFileRows() {
  }

  /**
   * 행을 id → 행으로 묶는다. 요청 id 중 DB에 없는 것은 맵에 없으므로 호출부가 NOT_FOUND로 응답한다.
   * 다른 여행의 행이 하나라도 섞이면 클라이언트 버그로 보고 부분 성공 없이 요청 전체를 거부한다.
   */
  static Map<Long, MediaFile> byIdInTrip(List<MediaFile> rows, Trip trip) {
    if (rows.stream().anyMatch(mf -> !mf.getTrip().getTripId().equals(trip.getTripId()))) {
      throw new CustomException(ResultCode.ACCESS_DENIED);
    }
    return rows.stream().collect(Collectors.toMap(MediaFile::getMediaFileId, Function.identity()));
  }
}
