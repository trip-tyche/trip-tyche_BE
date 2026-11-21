package com.triptyche.backend.domain.user.dto;

import java.util.List;

/**
 * 마이 페이지 통계. 프론트 {@code UserStats} 타입(src/domains/user/utils/stats.ts)과 필드가 1:1로 맞는다.
 */
public record UserStatsResponse(
        int tripsCount,
        int totalPhotos,
        int locatedPhotos,
        int unlocatedPhotos,
        int countriesCount,
        MostPhotographedDay mostPhotographedDay,
        List<TripStat> byTrip,
        List<CountryStat> byCountry
) {

  public record TripStat(
          String tripKey,
          String tripTitle,
          String startDate,
          String endDate,
          int photoCount
  ) {

  }

  /**
   * @param country 국가 키 (예: "🇯🇵/일본/JAPAN"). 국내 지역 접미사는 떼어낸 값이다.
   */
  public record CountryStat(
          String country,
          String emoji,
          String name,
          int visits,
          int photoCount
  ) {

  }

  /**
   * @param date  YYYY-MM-DD
   * @param label 부제 (국가명 또는 여행 제목)
   */
  public record MostPhotographedDay(
          String date,
          int count,
          String label
  ) {

  }
}
