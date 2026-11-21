package com.triptyche.backend.domain.user.service;

import static com.triptyche.backend.global.util.DateFormatter.formatLocalDateToString;

import com.triptyche.backend.domain.media.dto.MediaStatRow;
import com.triptyche.backend.domain.media.service.MediaQueryService;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.repository.TripRepository;
import com.triptyche.backend.domain.user.dto.UserStatsResponse;
import com.triptyche.backend.domain.user.dto.UserStatsResponse.CountryStat;
import com.triptyche.backend.domain.user.dto.UserStatsResponse.MostPhotographedDay;
import com.triptyche.backend.domain.user.dto.UserStatsResponse.TripStat;
import com.triptyche.backend.domain.user.model.User;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마이 페이지 통계 집계.
 *
 * <p>프론트 aggregateUserStats(src/domains/user/utils/stats.ts)를 옮긴 것이다. 규칙을 바꾸면 양쪽을 함께 맞춘다.
 * 여행 목록은 {@code GET /v1/trips}와 같은 집합·순서, 사진은 여행별 media_file 전체 행(처리 중 포함)이다.
 * 여행 수와 관계없이 쿼리 2회(여행 1 + 미디어 1)로 끝난다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserStatsService {

  /** 날짜 정보 없음을 의미하는 기본값(1980-01-01). 이 날짜의 사진은 날짜별 집계에서 뺀다. */
  private static final LocalDate DATE_NONE = LocalDate.of(1980, 1, 1);

  private final TripRepository tripRepository;
  private final MediaQueryService mediaQueryService;

  public UserStatsResponse getUserStats(User user) {
    List<Trip> trips = tripRepository.findAllAccessibleTripsWithOwner(user.getUserId());
    List<Long> tripIds = trips.stream()
            .filter(UserStatsService::hasTripKey)
            .map(Trip::getTripId)
            .toList();
    Map<Long, List<MediaStatRow>> mediaByTrip = mediaQueryService.findStatRowsByTripIds(tripIds);
    return aggregate(trips, mediaByTrip);
  }

  private UserStatsResponse aggregate(List<Trip> trips, Map<Long, List<MediaStatRow>> mediaByTrip) {
    List<TripStat> byTrip = new ArrayList<>();
    Map<String, CountryStat> countryMap = new LinkedHashMap<>();
    Map<LocalDate, Integer> dayCount = new LinkedHashMap<>();
    Map<LocalDate, String> dayLabel = new HashMap<>();
    int totalPhotos = 0;
    int locatedPhotos = 0;

    for (Trip trip : trips) {
      List<MediaStatRow> media = hasTripKey(trip)
              ? mediaByTrip.getOrDefault(trip.getTripId(), List.of())
              : List.of();
      int photoCount = media.size();
      totalPhotos += photoCount;
      locatedPhotos += (int) media.stream().filter(UserStatsService::hasValidLocation).count();

      if (hasTripKey(trip)) {
        byTrip.add(toTripStat(trip, photoCount));
      }
      if (!isPlaceholderCountry(trip.getCountry())) {
        // 국내 여행은 지역이 붙는다('…/SOUTH KOREA/제주'). 방문 국가는 나라 단위로 센다.
        countryMap.merge(countryKey(trip.getCountry()), toCountryStat(trip, photoCount),
                UserStatsService::addVisit);
      }
      countDays(trip, media, dayCount, dayLabel);
    }

    // List.sort는 안정 정렬이다. 사진 수가 같으면 여행 목록(국가는 첫 등장) 순서를 유지한다.
    byTrip.sort(Comparator.comparingInt(TripStat::photoCount).reversed());
    List<CountryStat> byCountry = new ArrayList<>(countryMap.values());
    byCountry.sort(Comparator.comparingInt(CountryStat::photoCount).reversed());

    return new UserStatsResponse(
            trips.size(),
            totalPhotos,
            locatedPhotos,
            totalPhotos - locatedPhotos,
            countryMap.size(),
            mostPhotographedDay(dayCount, dayLabel),
            byTrip,
            byCountry
    );
  }

  private static TripStat toTripStat(Trip trip, int photoCount) {
    return new TripStat(
            trip.getTripKey(),
            trip.getTripTitle(),
            formatLocalDateToString(trip.getStartDate()),
            formatLocalDateToString(trip.getEndDate()),
            photoCount
    );
  }

  private static CountryStat toCountryStat(Trip trip, int photoCount) {
    String country = trip.getCountry();
    return new CountryStat(countryKey(country), countryEmoji(country), countryName(country), 1, photoCount);
  }

  /** 같은 나라의 두 번째 이후 여행. 이모지·이름은 처음 등장한 여행의 값을 유지한다. */
  private static CountryStat addVisit(CountryStat existing, CountryStat next) {
    return new CountryStat(existing.country(), existing.emoji(), existing.name(),
            existing.visits() + 1, existing.photoCount() + next.photoCount());
  }

  private static void countDays(Trip trip, List<MediaStatRow> media,
          Map<LocalDate, Integer> dayCount, Map<LocalDate, String> dayLabel) {
    for (MediaStatRow row : media) {
      if (row.recordDate() == null) {
        continue;
      }
      LocalDate day = row.recordDate().toLocalDate();
      if (day.equals(DATE_NONE)) {
        continue;
      }
      dayCount.merge(day, 1, Integer::sum);
      dayLabel.putIfAbsent(day, dayLabelOf(trip));
    }
  }

  /** 사진 수가 같은 날이 여럿이면 먼저 집계된 날(여행 목록 → 사진 순)이 이긴다. */
  private static MostPhotographedDay mostPhotographedDay(Map<LocalDate, Integer> dayCount,
          Map<LocalDate, String> dayLabel) {
    MostPhotographedDay best = null;
    for (Map.Entry<LocalDate, Integer> entry : dayCount.entrySet()) {
      if (best == null || entry.getValue() > best.count()) {
        LocalDate day = entry.getKey();
        best = new MostPhotographedDay(formatLocalDateToString(day), entry.getValue(), dayLabel.get(day));
      }
    }
    return best;
  }

  private static String dayLabelOf(Trip trip) {
    String name = countryName(trip.getCountry());
    if (!name.isEmpty()) {
      return name;
    }
    return trip.getTripTitle() == null ? "" : trip.getTripTitle();
  }

  private static boolean hasTripKey(Trip trip) {
    return trip.getTripKey() != null && !trip.getTripKey().isEmpty();
  }

  /** 프론트 hasValidLocation: 위도·경도가 모두 truthy(null·0·NaN 아님)여야 위치 있음으로 본다. */
  private static boolean hasValidLocation(MediaStatRow row) {
    return isTruthy(row.latitude()) && isTruthy(row.longitude());
  }

  private static boolean isTruthy(Double value) {
    return value != null && value != 0 && !value.isNaN();
  }

  /** 집계에서 제외할 빈/플레이스홀더 국가 (예: "👋/트립티케/TRIP TYCHE") */
  private static boolean isPlaceholderCountry(String country) {
    return country == null || country.isEmpty()
            || country.contains("트립티케") || country.contains("TRIP TYCHE");
  }

  /** "🇰🇷/대한민국/SOUTH KOREA/제주" → "🇰🇷/대한민국/SOUTH KOREA" (앞 3칸) */
  private static String countryKey(String country) {
    String[] parts = splitBySlash(country);
    return String.join("/", Arrays.copyOfRange(parts, 0, Math.min(3, parts.length)));
  }

  /** "🇯🇵/일본/JAPAN" → "🇯🇵". 구분자가 없으면 이모지 자리에 본문이 새지 않도록 빈 문자열. */
  private static String countryEmoji(String country) {
    String value = country == null ? "" : country;
    return value.contains("/") ? splitBySlash(value)[0] : "";
  }

  /** "🇯🇵/일본/JAPAN" → "일본". 구분자가 없거나 이름 칸이 비면 원본 문자열. */
  private static String countryName(String country) {
    String value = country == null ? "" : country;
    if (!value.contains("/")) {
      return value;
    }
    String name = splitBySlash(value)[1];
    return name.isEmpty() ? value : name;
  }

  /** JS String.split('/')과 같게 끝의 빈 칸을 버리지 않는다. */
  private static String[] splitBySlash(String value) {
    return (value == null ? "" : value).split("/", -1);
  }
}
