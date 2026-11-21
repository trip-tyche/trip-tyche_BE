package com.triptyche.backend.domain.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triptyche.backend.domain.media.dto.MediaStatRow;
import com.triptyche.backend.domain.media.service.MediaQueryService;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.model.TripStatus;
import com.triptyche.backend.domain.trip.repository.TripRepository;
import com.triptyche.backend.domain.user.dto.UserStatsResponse;
import com.triptyche.backend.domain.user.dto.UserStatsResponse.CountryStat;
import com.triptyche.backend.domain.user.dto.UserStatsResponse.TripStat;
import com.triptyche.backend.domain.user.model.User;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class UserStatsServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String JAPAN = "🇯🇵/일본/JAPAN";
  private static final String KOREA = "🇰🇷/대한민국/SOUTH KOREA";

  @Mock
  private TripRepository tripRepository;
  @Mock
  private MediaQueryService mediaQueryService;

  @InjectMocks
  private UserStatsService userStatsService;

  private User user;
  private final List<Trip> trips = new ArrayList<>();
  private final Map<Long, List<MediaStatRow>> mediaByTrip = new HashMap<>();

  @BeforeEach
  void setUp() {
    user = User.builder()
        .userId(1L)
        .userName("테스터")
        .userNickName("tester")
        .userEmail("tester@example.com")
        .provider("google")
        .build();
  }

  private Trip addTrip(String tripKey, String title, String country) {
    Trip trip = Trip.builder()
        .tripId((long) trips.size() + 1)
        .tripKey(tripKey)
        .user(user)
        .tripTitle(title)
        .country(country)
        .startDate(LocalDate.of(2024, 1, 1))
        .endDate(LocalDate.of(2024, 1, 2))
        .hashtags("")
        .status(TripStatus.CONFIRMED)
        .build();
    trips.add(trip);
    return trip;
  }

  private void addMedia(Trip trip, LocalDateTime recordDate, Double latitude, Double longitude) {
    mediaByTrip.computeIfAbsent(trip.getTripId(), id -> new ArrayList<>())
        .add(new MediaStatRow(trip.getTripId(), recordDate, latitude, longitude));
  }

  private UserStatsResponse getStats() {
    given(tripRepository.findAllAccessibleTripsWithOwner(user.getUserId())).willReturn(trips);
    given(mediaQueryService.findStatRowsByTripIds(anyCollection())).willReturn(mediaByTrip);
    return userStatsService.getUserStats(user);
  }

  /**
   * 프론트 aggregateUserStats를 같은 입력으로 돌린 결과(expected.json)와 응답 JSON 전체를 비교한다.
   * 골든 파일 재생성 방법은 src/test/resources/user-stats/generate-expected.ts 참고.
   */
  @Nested
  @DisplayName("프론트 aggregateUserStats 패리티")
  class FrontendParity {

    static Stream<String> fixtureNames() throws IOException {
      List<String> names = new ArrayList<>();
      readResource("fixtures.json").fieldNames().forEachRemaining(names::add);
      return names.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtureNames")
    @DisplayName("같은 입력이면 프론트와 같은 JSON을 돌려준다")
    void matchesFrontend(String fixtureName) throws IOException {
      for (JsonNode tripNode : readResource("fixtures.json").get(fixtureName)) {
        Trip trip = Trip.builder()
            .tripId((long) trips.size() + 1)
            .tripKey(textOrNull(tripNode, "tripKey"))
            .user(user)
            .tripTitle(textOrNull(tripNode, "tripTitle"))
            .country(textOrNull(tripNode, "country"))
            .startDate(LocalDate.parse(tripNode.get("startDate").asText()))
            .endDate(LocalDate.parse(tripNode.get("endDate").asText()))
            .hashtags("")
            .status(TripStatus.CONFIRMED)
            .build();
        trips.add(trip);
        // tripKey 없는 여행의 행도 넣어 둔다. 서비스가 프론트처럼 무시해야 한다.
        for (JsonNode media : tripNode.get("media")) {
          String recordDate = textOrNull(media, "recordDate");
          addMedia(trip,
              recordDate == null ? null : LocalDateTime.parse(recordDate),
              media.get("latitude").isNull() ? null : media.get("latitude").asDouble(),
              media.get("longitude").isNull() ? null : media.get("longitude").asDouble());
        }
      }

      JsonNode actual = MAPPER.valueToTree(getStats());

      assertThat(actual).isEqualTo(readResource("expected.json").get(fixtureName));
    }

    private static String textOrNull(JsonNode node, String field) {
      JsonNode value = node.get(field);
      return value == null || value.isNull() ? null : value.asText();
    }

    private static JsonNode readResource(String name) throws IOException {
      try (InputStream in = UserStatsServiceTest.class.getResourceAsStream("/user-stats/" + name)) {
        return MAPPER.readTree(in);
      }
    }
  }

  @Test
  @DisplayName("여행 수와 관계없이 여행 1회·미디어 1회만 조회한다")
  void loadsWithBoundedQueries() {
    for (int i = 0; i < 5; i++) {
      addTrip("K" + i, "여행" + i, JAPAN);
    }

    getStats();

    verify(tripRepository, times(1)).findAllAccessibleTripsWithOwner(user.getUserId());
    verify(mediaQueryService, times(1)).findStatRowsByTripIds(List.of(1L, 2L, 3L, 4L, 5L));
  }

  @Test
  @DisplayName("여행이 없으면 0과 빈 목록, mostPhotographedDay는 null이다")
  void noTrips() {
    UserStatsResponse stats = getStats();

    assertThat(stats).isEqualTo(new UserStatsResponse(0, 0, 0, 0, 0, null, List.of(), List.of()));
  }

  @Test
  @DisplayName("사진 없는 여행도 byTrip(0장)과 방문 국가에 들어간다")
  void tripWithoutPhotos() {
    addTrip("K1", "빈 여행", JAPAN);

    UserStatsResponse stats = getStats();

    assertThat(stats.byTrip()).extracting(TripStat::tripKey, TripStat::photoCount).containsExactly(tuple("K1", 0));
    assertThat(stats.byCountry()).extracting(CountryStat::visits, CountryStat::photoCount)
        .containsExactly(tuple(1, 0));
    assertThat(stats.mostPhotographedDay()).isNull();
  }

  @Test
  @DisplayName("위도·경도 중 하나라도 0이나 null이면 위치 없음이다")
  void locatedRequiresBothCoordinates() {
    Trip trip = addTrip("K1", "여행", JAPAN);
    LocalDateTime at = LocalDateTime.of(2024, 1, 1, 10, 0);
    addMedia(trip, at, 35.6, 139.7);
    addMedia(trip, at, -33.9, -151.2);
    addMedia(trip, at, 0.0, 0.0);
    addMedia(trip, at, 35.6, 0.0);
    addMedia(trip, at, 0.0, 139.7);
    addMedia(trip, at, -0.0, 139.7);
    addMedia(trip, at, null, null);

    UserStatsResponse stats = getStats();

    assertThat(stats.totalPhotos()).isEqualTo(7);
    assertThat(stats.locatedPhotos()).isEqualTo(2);
    assertThat(stats.unlocatedPhotos()).isEqualTo(5);
  }

  @Test
  @DisplayName("1980-01-01(시각 무관)과 null 날짜는 날짜별 집계에서 빠지지만 사진 수에는 들어간다")
  void defaultDateExcludedFromDays() {
    Trip trip = addTrip("K1", "여행", JAPAN);
    addMedia(trip, LocalDateTime.of(1980, 1, 1, 0, 0), 1.0, 1.0);
    addMedia(trip, LocalDateTime.of(1980, 1, 1, 9, 30), 1.0, 1.0);
    addMedia(trip, null, 1.0, 1.0);
    addMedia(trip, LocalDateTime.of(2024, 3, 2, 10, 0), 1.0, 1.0);

    UserStatsResponse stats = getStats();

    assertThat(stats.totalPhotos()).isEqualTo(4);
    assertThat(stats.mostPhotographedDay())
        .isEqualTo(new UserStatsResponse.MostPhotographedDay("2024-03-02", 1, "일본"));
  }

  @Test
  @DisplayName("국내 여행의 지역 접미사는 떼고 나라 단위로 묶어 방문 횟수를 센다")
  void domesticRegionsCollapseToCountry() {
    Trip jeju = addTrip("K1", "제주", KOREA + "/제주");
    Trip seoul = addTrip("K2", "서울", KOREA + "/서울");
    addMedia(jeju, LocalDateTime.of(2024, 5, 1, 10, 0), 33.4, 126.5);
    addMedia(seoul, LocalDateTime.of(2024, 6, 1, 10, 0), 37.5, 127.0);
    addMedia(seoul, LocalDateTime.of(2024, 6, 1, 11, 0), 37.5, 127.0);

    UserStatsResponse stats = getStats();

    assertThat(stats.countriesCount()).isEqualTo(1);
    assertThat(stats.byCountry()).containsExactly(new CountryStat(KOREA, "🇰🇷", "대한민국", 2, 3));
  }

  @Test
  @DisplayName("플레이스홀더·빈 국가는 국가 집계에서 빠지고 사진 수와 날짜 집계에는 남는다")
  void placeholderCountriesExcluded() {
    Trip guide = addTrip("K1", "가이드", "👋/트립티케/TRIP TYCHE");
    addTrip("K2", "영문", "TRIP TYCHE");
    addTrip("K3", "빈 값", "");
    addTrip("K4", "null", null);
    addMedia(guide, LocalDateTime.of(2024, 1, 1, 10, 0), 1.0, 1.0);

    UserStatsResponse stats = getStats();

    assertThat(stats.countriesCount()).isZero();
    assertThat(stats.byCountry()).isEmpty();
    assertThat(stats.tripsCount()).isEqualTo(4);
    assertThat(stats.totalPhotos()).isEqualTo(1);
    // 프론트와 같이 부제는 국가 이름 칸을 그대로 쓴다.
    assertThat(stats.mostPhotographedDay().label()).isEqualTo("트립티케");
  }

  @Test
  @DisplayName("사진 수가 같으면 여행은 목록 순서, 국가는 첫 등장 순서를 유지한다")
  void stableOrderOnTies() {
    Trip a = addTrip("A", "A", "🇫🇷/프랑스/FRANCE");
    Trip b = addTrip("B", "B", "🇮🇹/이탈리아/ITALY");
    Trip c = addTrip("C", "C", "🇪🇸/스페인/SPAIN");
    addMedia(a, LocalDateTime.of(2024, 1, 1, 10, 0), 1.0, 1.0);
    addMedia(b, LocalDateTime.of(2024, 1, 2, 10, 0), 1.0, 1.0);
    addMedia(c, LocalDateTime.of(2024, 1, 3, 10, 0), 1.0, 1.0);
    addMedia(c, LocalDateTime.of(2024, 1, 3, 11, 0), 1.0, 1.0);

    UserStatsResponse stats = getStats();

    assertThat(stats.byTrip()).extracting(TripStat::tripKey).containsExactly("C", "A", "B");
    assertThat(stats.byCountry()).extracting(CountryStat::name).containsExactly("스페인", "프랑스", "이탈리아");
  }

  @Test
  @DisplayName("가장 많이 찍은 날이 동률이면 먼저 집계된 날이 이기고, 부제는 그날을 처음 센 여행 기준이다")
  void mostPhotographedDayTieAndLabel() {
    Trip titled = addTrip("A", "제목만", "");
    Trip italy = addTrip("B", "B", "🇮🇹/이탈리아/ITALY");
    addMedia(titled, LocalDateTime.of(2024, 1, 5, 10, 0), 1.0, 1.0);
    addMedia(titled, LocalDateTime.of(2024, 1, 4, 10, 0), 1.0, 1.0);
    addMedia(italy, LocalDateTime.of(2024, 1, 4, 23, 59, 59), 1.0, 1.0);
    addMedia(italy, LocalDateTime.of(2024, 1, 5, 0, 0), 1.0, 1.0);

    UserStatsResponse stats = getStats();

    // 국가 이름이 없으면 여행 제목을 부제로 쓴다.
    assertThat(stats.mostPhotographedDay())
        .isEqualTo(new UserStatsResponse.MostPhotographedDay("2024-01-05", 2, "제목만"));
  }

  @Test
  @DisplayName("tripKey 없는 여행은 tripsCount·국가에는 들어가고 byTrip과 사진 집계에서는 빠진다")
  void tripWithoutKey() {
    Trip noKey = addTrip(null, "키 없음", JAPAN);
    Trip keyed = addTrip("K2", "키 있음", JAPAN);
    addMedia(noKey, LocalDateTime.of(2024, 1, 1, 10, 0), 1.0, 1.0);
    addMedia(keyed, LocalDateTime.of(2024, 1, 1, 10, 0), 1.0, 1.0);

    UserStatsResponse stats = getStats();

    verify(mediaQueryService).findStatRowsByTripIds(List.of(keyed.getTripId()));
    assertThat(stats.tripsCount()).isEqualTo(2);
    assertThat(stats.totalPhotos()).isEqualTo(1);
    assertThat(stats.byTrip()).extracting(TripStat::tripKey).containsExactly("K2");
    assertThat(stats.byCountry()).containsExactly(new CountryStat(JAPAN, "🇯🇵", "일본", 2, 1));
  }
}
