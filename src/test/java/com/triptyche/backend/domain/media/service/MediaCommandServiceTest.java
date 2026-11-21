package com.triptyche.backend.domain.media.service;

import static org.mockito.ArgumentMatchers.eq;
import com.triptyche.backend.domain.media.dto.MediaLocationEditRequest;
import com.triptyche.backend.domain.media.dto.MediaBatchEditRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.triptyche.backend.domain.media.dto.MediaBatchDeleteRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingResponse;
import com.triptyche.backend.domain.media.dto.MediaReprocessRequest;
import com.triptyche.backend.domain.media.event.MediaFileRegisteredEvent;
import com.triptyche.backend.domain.media.event.MediaFilesS3DeleteRequestedEvent;
import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.media.model.ProcessingStatus;
import com.triptyche.backend.domain.media.repository.MediaFileRepository;
import com.triptyche.backend.domain.trip.model.PinPoint;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.service.PinPointService;
import com.triptyche.backend.domain.trip.service.TripAccessGuard;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.s3.S3KeyResolver;
import com.triptyche.backend.global.s3.S3UploadService;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class MediaCommandServiceTest {

    @Mock
    private MediaFileRepository mediaFileRepository;
    @Mock
    private PinPointService pinPointService;
    @Mock
    private S3KeyResolver s3KeyResolver;
    @Mock
    private TripAccessGuard tripAccessGuard;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private S3UploadService s3UploadService;

    @InjectMocks
    private MediaCommandService mediaCommandService;

    private static final String TRIP_KEY = "TRIP-KEY-001";
    private static final Long TRIP_ID = 42L;
    private static final Long USER_ID = 10L;
    private static final Long OTHER_TRIP_ID = 99L;
    private static final String URL_PREFIX = "https://s3.example.com/";

    private User user;
    private Trip trip;

    @BeforeEach
    void setUp() {
        user = User.builder()
                .userId(USER_ID)
                .userName("테스터")
                .userNickName("tester")
                .userEmail("tester@example.com")
                .provider("google")
                .build();

        trip = Trip.builder()
                .tripId(TRIP_ID)
                .tripTitle("테스트 여행")
                .country("일본")
                .user(user)
                .build();
    }

    /** v2 흐름 행. status가 null이면 presign만 끝난 미등록 행이다. */
    private MediaFile v2Row(Long id, Trip owner, ProcessingStatus status) {
        return MediaFile.builder()
                .mediaFileId(id)
                .trip(owner)
                .mediaType("image/webp")
                .mediaKey("processed/" + owner.getTripId() + "/uuid" + id + ".webp")
                .tempKey("temp/" + owner.getTripId() + "/uuid" + id + ".jpg")
                .finalKey("processed/" + owner.getTripId() + "/uuid" + id + ".webp")
                .processingStatus(status)
                .build();
    }

    private MediaProcessingRequest.Item reqItem(Long id) {
        return new MediaProcessingRequest.Item(id, "2024-01-01T12:00:00", 37.5, 127.0);
    }

    private void stubBuildUrl() {
        given(s3KeyResolver.buildUrl(any())).willAnswer(inv -> URL_PREFIX + inv.getArgument(0));
    }

    private List<MediaFileRegisteredEvent> publishedRegisteredEvents() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        return captor.getAllValues().stream()
                .filter(MediaFileRegisteredEvent.class::isInstance)
                .map(MediaFileRegisteredEvent.class::cast)
                .toList();
    }

    @Nested
    @DisplayName("requestProcessing()")
    class MarkUploadedAndEnqueue {

        private PinPoint pinPoint;

        @BeforeEach
        void setUpTrip() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            pinPoint = PinPoint.builder()
                    .pinPointId(1L)
                    .trip(trip)
                    .latitude(37.5)
                    .longitude(127.0)
                    .build();
        }

        @Test
        @DisplayName("happy path: 2개 row → 응답 2건, status=UPLOADED, currentUrl/finalUrl 올바름")
        void happyPath_twoItems_returnsCorrectResponse() {
            // given
            MediaFile mf1 = v2Row(101L, trip, null);
            MediaFile mf2 = v2Row(102L, trip, null);

            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf1, mf2));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();

            MediaProcessingRequest request = new MediaProcessingRequest(List.of(
                    new MediaProcessingRequest.Item(101L, "2024-01-01T12:00:00", 37.5, 127.0),
                    new MediaProcessingRequest.Item(102L, "2024-01-01T13:00:00", 37.5, 127.0)
            ));

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(user, TRIP_KEY, request);

            // then
            assertThat(response.items()).hasSize(2);

            MediaProcessingResponse.Item item1 = response.items().get(0);
            assertThat(item1.mediaFileId()).isEqualTo(101L);
            assertThat(item1.currentUrl()).isEqualTo(URL_PREFIX + "temp/42/uuid101.jpg");
            assertThat(item1.finalUrl()).isEqualTo(URL_PREFIX + "processed/42/uuid101.webp");
            assertThat(item1.status()).isEqualTo(ProcessingStatus.UPLOADED.name());

            MediaProcessingResponse.Item item2 = response.items().get(1);
            assertThat(item2.mediaFileId()).isEqualTo(102L);
            assertThat(item2.status()).isEqualTo(ProcessingStatus.UPLOADED.name());
            assertThat(mf1.getMediaLink()).isEqualTo(URL_PREFIX + "temp/42/uuid101.jpg");
        }

        @Test
        @DisplayName("v2 이벤트 발행 검증: 미등록 행 1개 → 이벤트 1회, flow=v2, tempKey/finalKey 포함")
        void publishesV2Event() {
            // given
            MediaFile mf = v2Row(101L, trip, null);

            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();

            // when
            mediaCommandService.requestProcessing(user, TRIP_KEY, new MediaProcessingRequest(List.of(reqItem(101L))));

            // then
            ArgumentCaptor<MediaFileRegisteredEvent> captor =
                    ArgumentCaptor.forClass(MediaFileRegisteredEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());

            MediaFileRegisteredEvent published = captor.getValue();
            assertThat(published.flow()).isEqualTo("v2");
            assertThat(published.tempKey()).isEqualTo("temp/42/uuid101.jpg");
            assertThat(published.finalKey()).isEqualTo("processed/42/uuid101.webp");
            assertThat(published.originalKey()).isNull();
            assertThat(published.mediaFileId()).isEqualTo(101L);
        }

        @Test
        @DisplayName("같은 요청 두 번 → 두 번째는 예외 없이 같은 응답, 이벤트 추가 없음, recordDate·위치 불변")
        void sameRequestTwice_isIdempotent() {
            // given
            MediaFile mf = v2Row(101L, trip, null);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();
            MediaProcessingRequest request = new MediaProcessingRequest(List.of(reqItem(101L)));

            MediaProcessingResponse first = mediaCommandService.requestProcessing(user, TRIP_KEY, request);
            LocalDateTime recordDateAfterFirst = mf.getRecordDate();

            // when
            MediaProcessingResponse second = mediaCommandService.requestProcessing(user, TRIP_KEY, request);

            // then
            assertThat(second).isEqualTo(first);
            assertThat(publishedRegisteredEvents()).hasSize(1);
            verify(pinPointService, times(1)).assignPinPoint(any(), any(), any(), any());
            assertThat(mf.getRecordDate()).isEqualTo(recordDateAfterFirst);
            assertThat(mf.getLatitude()).isEqualTo(37.5);
            assertThat(mf.getLongitude()).isEqualTo(127.0);
            assertThat(mf.getPinPoint()).isSameAs(pinPoint);
        }

        @Test
        @DisplayName("이미 등록된 행에 다른 날짜·위치로 재요청 → 먼저 등록된 값 유지, 이벤트 없음")
        void alreadyUploaded_keepsFirstRegisteredMetadata() {
            // given: 등록 후 사용자가 위치를 고친 상태라고 가정
            MediaFile mf = v2Row(101L, trip, ProcessingStatus.UPLOADED);
            LocalDateTime registeredDate = LocalDateTime.of(2024, 1, 1, 12, 0);
            mf.updateRecordDate(registeredDate);
            mf.updateLocation(35.0, 139.0, pinPoint);

            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            stubBuildUrl();

            MediaProcessingRequest retry = new MediaProcessingRequest(List.of(
                    new MediaProcessingRequest.Item(101L, "2030-05-05T05:05:05", 10.0, 20.0)));

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(user, TRIP_KEY, retry);

            // then
            assertThat(response.items()).singleElement()
                    .extracting(MediaProcessingResponse.Item::status)
                    .isEqualTo(ProcessingStatus.UPLOADED.name());
            assertThat(mf.getRecordDate()).isEqualTo(registeredDate);
            assertThat(mf.getLatitude()).isEqualTo(35.0);
            assertThat(mf.getLongitude()).isEqualTo(139.0);
            verify(pinPointService, never()).assignPinPoint(any(), any(), any(), any());
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("혼합 배치(미등록 2 + UPLOADED 1 + PROCESSED 1) → 응답 4건 요청 순서, 이벤트 2회")
        void mixedBatch_respondsInRequestOrder_andPublishesOnlyForNewRows() {
            // given: 잠금 조회는 id 오름차순으로 돌려준다
            MediaFile new1 = v2Row(101L, trip, null);
            MediaFile new2 = v2Row(102L, trip, null);
            MediaFile uploaded = v2Row(103L, trip, ProcessingStatus.UPLOADED);
            MediaFile processed = v2Row(104L, trip, ProcessingStatus.PROCESSED);
            given(mediaFileRepository.findAllByIdForUpdate(any()))
                    .willReturn(List.of(new1, new2, uploaded, processed));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();

            MediaProcessingRequest request = new MediaProcessingRequest(List.of(
                    reqItem(104L), reqItem(101L), reqItem(103L), reqItem(102L)));

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(user, TRIP_KEY, request);

            // then
            assertThat(response.items())
                    .extracting(MediaProcessingResponse.Item::mediaFileId, MediaProcessingResponse.Item::status)
                    .containsExactly(
                            tuple(104L, "PROCESSED"),
                            tuple(101L, "UPLOADED"),
                            tuple(103L, "UPLOADED"),
                            tuple(102L, "UPLOADED"));
            assertThat(publishedRegisteredEvents())
                    .extracting(MediaFileRegisteredEvent::mediaFileId)
                    .containsExactly(101L, 102L);
        }

        @Test
        @DisplayName("PROCESSED 행 → currentUrl == finalUrl (임시 원본 URL을 주지 않는다)")
        void processed_currentUrlIsFinalUrl() {
            // given
            MediaFile processed = v2Row(104L, trip, ProcessingStatus.PROCESSED);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(processed));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(
                    user, TRIP_KEY, new MediaProcessingRequest(List.of(reqItem(104L))));

            // then
            MediaProcessingResponse.Item item = response.items().get(0);
            assertThat(item.finalUrl()).isEqualTo(URL_PREFIX + "processed/42/uuid104.webp");
            assertThat(item.currentUrl()).isEqualTo(item.finalUrl());
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("FAILED 행 → 예외 없음, status=FAILED, 이벤트 0회")
        void failed_returnsFailedWithoutEvent() {
            // given
            MediaFile failed = v2Row(105L, trip, ProcessingStatus.FAILED);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(failed));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(
                    user, TRIP_KEY, new MediaProcessingRequest(List.of(reqItem(105L))));

            // then
            MediaProcessingResponse.Item item = response.items().get(0);
            assertThat(item.status()).isEqualTo(ProcessingStatus.FAILED.name());
            assertThat(item.currentUrl()).isEqualTo(URL_PREFIX + "temp/42/uuid105.jpg");
            assertThat(item.finalUrl()).isEqualTo(URL_PREFIX + "processed/42/uuid105.webp");
            assertThat(failed.getProcessingStatus()).isEqualTo(ProcessingStatus.FAILED);
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("tempKey == null 행(v1·시드) → LEGACY, 이벤트 0회")
        void legacyRow_returnsLegacyWithoutEvent() {
            // given
            MediaFile legacy = MediaFile.builder()
                    .mediaFileId(106L)
                    .trip(trip)
                    .mediaKey("originals/42/a.jpg")
                    .mediaLink("https://cdn/bucket/originals/42/a.webp")
                    .build();
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(legacy));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(
                    user, TRIP_KEY, new MediaProcessingRequest(List.of(reqItem(106L))));

            // then
            MediaProcessingResponse.Item item = response.items().get(0);
            assertThat(item.status()).isEqualTo("LEGACY");
            assertThat(item.currentUrl()).isEqualTo("https://cdn/bucket/originals/42/a.webp");
            assertThat(item.finalUrl()).isEqualTo("https://cdn/bucket/originals/42/a.webp");
            assertThat(legacy.getProcessingStatus()).isNull();
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("없는 id가 섞임 → 그 항목만 NOT_FOUND(URL null), 나머지는 정상 처리")
        void unknownId_onlyThatItemIsNotFound() {
            // given
            MediaFile mf = v2Row(101L, trip, null);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(
                    user, TRIP_KEY, new MediaProcessingRequest(List.of(reqItem(999L), reqItem(101L))));

            // then
            assertThat(response.items()).containsExactly(
                    new MediaProcessingResponse.Item(999L, null, null, MediaProcessingResponse.NOT_FOUND_STATUS),
                    new MediaProcessingResponse.Item(101L, URL_PREFIX + "temp/42/uuid101.jpg",
                            URL_PREFIX + "processed/42/uuid101.webp", "UPLOADED"));
            assertThat(publishedRegisteredEvents())
                    .extracting(MediaFileRegisteredEvent::mediaFileId)
                    .containsExactly(101L);
        }

        @Test
        @DisplayName("다른 trip의 row가 섞임 → ACCESS_DENIED, 어떤 행도 바뀌지 않음")
        void mediaFileBelongsToDifferentTrip_throwsAccessDenied() {
            // given
            Trip otherTrip = Trip.builder()
                    .tripId(OTHER_TRIP_ID)
                    .tripTitle("남의 여행")
                    .country("프랑스")
                    .user(user)
                    .build();

            MediaFile own = v2Row(101L, trip, null);
            MediaFile foreign = v2Row(102L, otherTrip, null);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(own, foreign));

            MediaProcessingRequest request = new MediaProcessingRequest(List.of(reqItem(101L), reqItem(102L)));

            // when / then
            assertThatThrownBy(() -> mediaCommandService.requestProcessing(user, TRIP_KEY, request))
                    .isInstanceOf(CustomException.class)
                    .extracting(e -> ((CustomException) e).getResultCode())
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            assertThat(own.getProcessingStatus()).isNull();
            assertThat(own.getRecordDate()).isNull();
            assertThat(own.getMediaLink()).isNull();
            assertThat(foreign.getProcessingStatus()).isNull();
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("요청 안에 같은 id 두 번 → 한 번만 조회·처리, 응답도 처음 위치에 한 건")
        void duplicateIdInRequest_isProcessedOnce() {
            // given
            MediaFile mf = v2Row(101L, trip, null);
            MediaFile other = v2Row(102L, trip, null);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(mf, other));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(List.of(pinPoint));
            given(pinPointService.assignPinPoint(any(), any(), any(), any())).willReturn(pinPoint);
            stubBuildUrl();

            MediaProcessingRequest request = new MediaProcessingRequest(List.of(
                    new MediaProcessingRequest.Item(101L, "2024-01-01T12:00:00", 37.5, 127.0),
                    reqItem(102L),
                    new MediaProcessingRequest.Item(101L, "2030-05-05T05:05:05", 10.0, 20.0)));

            // when
            MediaProcessingResponse response = mediaCommandService.requestProcessing(user, TRIP_KEY, request);

            // then
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Collection<Long>> idsCaptor = ArgumentCaptor.forClass(Collection.class);
            verify(mediaFileRepository).findAllByIdForUpdate(idsCaptor.capture());
            assertThat(idsCaptor.getValue()).containsExactly(101L, 102L);

            assertThat(response.items())
                    .extracting(MediaProcessingResponse.Item::mediaFileId)
                    .containsExactly(101L, 102L);
            assertThat(publishedRegisteredEvents())
                    .extracting(MediaFileRegisteredEvent::mediaFileId)
                    .containsExactly(101L, 102L);
            verify(pinPointService, times(2)).assignPinPoint(any(), any(), any(), any());
            assertThat(mf.getRecordDate()).isEqualTo(LocalDateTime.of(2024, 1, 1, 12, 0));
            assertThat(mf.getLatitude()).isEqualTo(37.5);
        }
    }

    @Nested
    @DisplayName("reprocess()")
    class Reprocess {

        @BeforeEach
        void setUpTrip() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
        }

        private MediaFile failedRow(Long id) {
            MediaFile mf = v2Row(id, trip, ProcessingStatus.UPLOADED);
            mf.markFailed("max retry exceeded");
            return mf;
        }

        private MediaReprocessRequest request(Long... ids) {
            return new MediaReprocessRequest(List.of(ids));
        }

        @Test
        @DisplayName("FAILED + 원본 있음 → UPLOADED, failureReason null, 이벤트 1회(flow=v2, tempKey·finalKey 포함)")
        void failedWithSource_restartsAndPublishes() {
            // given
            MediaFile failed = failedRow(201L);
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(201L)))
                    .willReturn(List.of(failed.getTempKey()));
            given(s3UploadService.exists(failed.getTempKey())).willReturn(true);
            given(mediaFileRepository.findAllByIdForUpdate(List.of(201L))).willReturn(List.of(failed));
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.reprocess(user, TRIP_KEY, request(201L));

            // then
            assertThat(response.items()).containsExactly(new MediaProcessingResponse.Item(
                    201L, URL_PREFIX + "temp/42/uuid201.jpg", URL_PREFIX + "processed/42/uuid201.webp", "UPLOADED"));
            assertThat(failed.getProcessingStatus()).isEqualTo(ProcessingStatus.UPLOADED);
            assertThat(failed.getFailureReason()).isNull();

            assertThat(publishedRegisteredEvents()).singleElement().satisfies(event -> {
                assertThat(event.mediaFileId()).isEqualTo(201L);
                assertThat(event.flow()).isEqualTo("v2");
                assertThat(event.tempKey()).isEqualTo("temp/42/uuid201.jpg");
                assertThat(event.finalKey()).isEqualTo("processed/42/uuid201.webp");
            });
        }

        @Test
        @DisplayName("FAILED + 원본 없음 → SOURCE_MISSING, 이벤트 0회, 상태 그대로 FAILED")
        void failedWithoutSource_returnsSourceMissing() {
            // given
            MediaFile failed = failedRow(202L);
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(202L)))
                    .willReturn(List.of(failed.getTempKey()));
            given(s3UploadService.exists(failed.getTempKey())).willReturn(false);
            given(mediaFileRepository.findAllByIdForUpdate(List.of(202L))).willReturn(List.of(failed));
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.reprocess(user, TRIP_KEY, request(202L));

            // then
            assertThat(response.items()).singleElement()
                    .extracting(MediaProcessingResponse.Item::status)
                    .isEqualTo(MediaProcessingResponse.SOURCE_MISSING_STATUS);
            assertThat(failed.getProcessingStatus()).isEqualTo(ProcessingStatus.FAILED);
            assertThat(failed.getFailureReason()).isEqualTo("max retry exceeded");
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("PROCESSED·UPLOADED 행 → 변경 없음, 이벤트 0회, 원본 확인도 하지 않는다")
        void nonFailedRows_areUnchanged() {
            // given
            MediaFile processed = v2Row(203L, trip, ProcessingStatus.PROCESSED);
            MediaFile uploaded = v2Row(204L, trip, ProcessingStatus.UPLOADED);
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(203L, 204L))).willReturn(List.of());
            given(mediaFileRepository.findAllByIdForUpdate(List.of(203L, 204L)))
                    .willReturn(List.of(processed, uploaded));
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.reprocess(user, TRIP_KEY, request(203L, 204L));

            // then
            assertThat(response.items())
                    .extracting(MediaProcessingResponse.Item::mediaFileId, MediaProcessingResponse.Item::status)
                    .containsExactly(tuple(203L, "PROCESSED"), tuple(204L, "UPLOADED"));
            assertThat(response.items().get(0).currentUrl()).isEqualTo(response.items().get(0).finalUrl());
            assertThat(processed.getProcessingStatus()).isEqualTo(ProcessingStatus.PROCESSED);
            assertThat(uploaded.getProcessingStatus()).isEqualTo(ProcessingStatus.UPLOADED);
            verifyNoInteractions(eventPublisher, s3UploadService);
        }

        @Test
        @DisplayName("같은 요청 두 번 → 두 번째는 이미 UPLOADED라 이벤트 0회")
        void sameRequestTwice_secondPublishesNothing() {
            // given: 두 번째 요청 때는 행이 이미 UPLOADED라 HEAD 대상이 없다
            MediaFile failed = failedRow(205L);
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(205L)))
                    .willReturn(List.of(failed.getTempKey()), List.of());
            given(s3UploadService.exists(failed.getTempKey())).willReturn(true);
            given(mediaFileRepository.findAllByIdForUpdate(List.of(205L))).willReturn(List.of(failed));
            stubBuildUrl();

            MediaProcessingResponse first = mediaCommandService.reprocess(user, TRIP_KEY, request(205L));

            // when
            MediaProcessingResponse second = mediaCommandService.reprocess(user, TRIP_KEY, request(205L));

            // then
            assertThat(second).isEqualTo(first);
            assertThat(publishedRegisteredEvents()).hasSize(1);
            verify(s3UploadService, times(1)).exists(any());
        }

        @Test
        @DisplayName("다른 여행 행이 섞임 → ACCESS_DENIED, 어떤 행도 바뀌지 않음")
        void foreignTripRow_throwsAccessDenied() {
            // given
            Trip otherTrip = Trip.builder().tripId(OTHER_TRIP_ID).tripTitle("남의 여행").user(user).build();
            MediaFile own = failedRow(206L);
            MediaFile foreign = v2Row(207L, otherTrip, ProcessingStatus.UPLOADED);
            foreign.markFailed("boom");
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(206L, 207L)))
                    .willReturn(List.of(own.getTempKey()));
            given(s3UploadService.exists(own.getTempKey())).willReturn(true);
            given(mediaFileRepository.findAllByIdForUpdate(List.of(206L, 207L))).willReturn(List.of(own, foreign));

            // when / then
            assertThatThrownBy(() -> mediaCommandService.reprocess(user, TRIP_KEY, request(206L, 207L)))
                    .isInstanceOf(CustomException.class)
                    .extracting(e -> ((CustomException) e).getResultCode())
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            assertThat(own.getProcessingStatus()).isEqualTo(ProcessingStatus.FAILED);
            assertThat(foreign.getProcessingStatus()).isEqualTo(ProcessingStatus.FAILED);
            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("행 없음 → NOT_FOUND, tempKey 없는 행 → LEGACY, 중복 id는 한 번만, 응답은 요청 순서")
        void notFoundLegacyAndDuplicates() {
            // given
            MediaFile legacy = MediaFile.builder()
                    .mediaFileId(208L)
                    .trip(trip)
                    .mediaKey("originals/42/a.jpg")
                    .mediaLink("https://cdn/bucket/originals/42/a.webp")
                    .processingStatus(ProcessingStatus.FAILED)
                    .build();
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(999L, 208L))).willReturn(List.of());
            given(mediaFileRepository.findAllByIdForUpdate(List.of(999L, 208L))).willReturn(List.of(legacy));

            // when
            MediaProcessingResponse response = mediaCommandService.reprocess(user, TRIP_KEY, request(999L, 208L, 999L));

            // then
            assertThat(response.items()).containsExactly(
                    new MediaProcessingResponse.Item(999L, null, null, MediaProcessingResponse.NOT_FOUND_STATUS),
                    new MediaProcessingResponse.Item(208L, "https://cdn/bucket/originals/42/a.webp",
                            "https://cdn/bucket/originals/42/a.webp", "LEGACY"));
            assertThat(legacy.getProcessingStatus()).isEqualTo(ProcessingStatus.FAILED);
            verifyNoInteractions(eventPublisher, s3UploadService);
        }

        @Test
        @DisplayName("HEAD를 모은 뒤 잠금 전에 FAILED가 된 행 → 잠금 안에서 원본을 확인하고 재처리한다")
        void becameFailedAfterHeadPhase_checksSourceInsideLock() {
            // given: 사전 조회 시점에는 FAILED가 아니었다
            MediaFile failed = failedRow(209L);
            given(mediaFileRepository.findFailedTempKeys(TRIP_ID, List.of(209L))).willReturn(List.of());
            given(mediaFileRepository.findAllByIdForUpdate(List.of(209L))).willReturn(List.of(failed));
            given(s3UploadService.exists(failed.getTempKey())).willReturn(true);
            stubBuildUrl();

            // when
            MediaProcessingResponse response = mediaCommandService.reprocess(user, TRIP_KEY, request(209L));

            // then
            assertThat(response.items()).singleElement()
                    .extracting(MediaProcessingResponse.Item::status)
                    .isEqualTo("UPLOADED");
            assertThat(publishedRegisteredEvents()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("deleteMultipleMediaFiles()")
    class DeleteMultipleMediaFiles {

        @Test
        @DisplayName("본·썸네일 키를 모두 S3 삭제 대상에 넣고, 썸네일 없는 사진은 본만 넣는다")
        void includesThumbnailKey() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            MediaFile withThumb = MediaFile.builder()
                    .mediaFileId(1L)
                    .trip(trip)
                    .mediaKey("processed/42/a.webp")
                    .mediaLink("https://cdn/bucket/processed/42/a.webp")
                    .thumbnailKey("processed/42/a_thumb.webp")
                    .build();
            MediaFile withoutThumb = MediaFile.builder()
                    .mediaFileId(2L)
                    .trip(trip)
                    .mediaKey("processed/42/b.webp")
                    .mediaLink("https://cdn/bucket/processed/42/b.webp")
                    .build();
            given(mediaFileRepository.findAllById(List.of(1L, 2L))).willReturn(List.of(withThumb, withoutThumb));
            given(s3KeyResolver.extractKey("https://cdn/bucket/processed/42/a.webp")).willReturn("processed/42/a.webp");
            given(s3KeyResolver.extractKey("https://cdn/bucket/processed/42/b.webp")).willReturn("processed/42/b.webp");

            mediaCommandService.deleteMultipleMediaFiles(user, TRIP_KEY, new MediaBatchDeleteRequest(List.of(1L, 2L)));

            ArgumentCaptor<MediaFilesS3DeleteRequestedEvent> captor =
                    ArgumentCaptor.forClass(MediaFilesS3DeleteRequestedEvent.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
            assertThat(captor.getAllValues())
                    .filteredOn(MediaFilesS3DeleteRequestedEvent.class::isInstance)
                    .singleElement()
                    .extracting(MediaFilesS3DeleteRequestedEvent::mediaKeys)
                    .asList()
                    .containsExactlyInAnyOrder("processed/42/a.webp", "processed/42/a_thumb.webp", "processed/42/b.webp");
        }
    }

    @Nested
    @DisplayName("여행 소속 검사 (IDOR)")
    class TripScope {

        private Trip otherTrip() {
            return Trip.builder().tripId(OTHER_TRIP_ID).tripTitle("남의 여행").user(user).build();
        }

        @Test
        @DisplayName("일괄 수정에 다른 여행의 사진이 섞이면 ACCESS_DENIED이고 아무것도 바뀌지 않는다")
        void update_givenForeignRow_throwsAccessDenied() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            MediaFile mine = v2Row(1L, trip, ProcessingStatus.PROCESSED);
            MediaFile foreign = v2Row(2L, otherTrip(), ProcessingStatus.PROCESSED);
            given(mediaFileRepository.findAllById(List.of(1L, 2L))).willReturn(List.of(mine, foreign));
            LocalDateTime newDate = LocalDateTime.of(2025, 5, 5, 5, 5);
            MediaBatchEditRequest request = new MediaBatchEditRequest(List.of(
                    new MediaBatchEditRequest.MediaFileUpdateRequest(1L, newDate, 1.0, 2.0),
                    new MediaBatchEditRequest.MediaFileUpdateRequest(2L, newDate, 1.0, 2.0)));

            assertThatThrownBy(() -> mediaCommandService.updateMultipleMediaFiles(user, TRIP_KEY, request))
                    .isInstanceOf(CustomException.class)
                    .extracting(e -> ((CustomException) e).getResultCode())
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            assertThat(foreign.getRecordDate()).isNull();
            assertThat(mine.getRecordDate()).isNull();
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("일괄 삭제에 다른 여행의 사진이 섞이면 ACCESS_DENIED이고 아무것도 지우지 않는다")
        void delete_givenForeignRow_throwsAccessDenied() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            MediaFile mine = v2Row(1L, trip, ProcessingStatus.PROCESSED);
            MediaFile foreign = v2Row(2L, otherTrip(), ProcessingStatus.PROCESSED);
            given(mediaFileRepository.findAllById(List.of(1L, 2L))).willReturn(List.of(mine, foreign));

            assertThatThrownBy(() -> mediaCommandService.deleteMultipleMediaFiles(
                    user, TRIP_KEY, new MediaBatchDeleteRequest(List.of(1L, 2L))))
                    .isInstanceOf(CustomException.class)
                    .extracting(e -> ((CustomException) e).getResultCode())
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            verify(mediaFileRepository, never()).deleteAll(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("다른 여행의 사진 위치는 수정할 수 없다")
        void updateLocation_givenForeignRow_throwsAccessDenied() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            MediaFile foreign = v2Row(2L, otherTrip(), ProcessingStatus.PROCESSED);
            given(mediaFileRepository.findById(2L)).willReturn(java.util.Optional.of(foreign));

            assertThatThrownBy(() -> mediaCommandService.updateImageLocation(
                    user, TRIP_KEY, 2L, new MediaLocationEditRequest(1.0, 2.0)))
                    .isInstanceOf(CustomException.class)
                    .extracting(e -> ((CustomException) e).getResultCode())
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            assertThat(foreign.getLatitude()).isNull();
            verify(pinPointService, never()).assignPinPointWithQuery(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("requestProcessing() 입력 기본값")
    class RequestProcessingDefaults {

        @Test
        @DisplayName("recordDate·위경도가 없거나 날짜 형식이 틀려도 500 없이 '날짜 없음'·'위치 없음'으로 등록한다")
        void missingOrMalformedMetadata_registersWithDefaults() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubBuildUrl();
            MediaFile noMeta = v2Row(1L, trip, null);
            MediaFile badDate = v2Row(2L, trip, null);
            given(mediaFileRepository.findAllByIdForUpdate(any())).willReturn(List.of(noMeta, badDate));
            given(pinPointService.findAllByTripId(TRIP_ID)).willReturn(new java.util.ArrayList<>());

            MediaProcessingResponse response = mediaCommandService.requestProcessing(user, TRIP_KEY,
                    new MediaProcessingRequest(List.of(
                            new MediaProcessingRequest.Item(1L, null, null, null),
                            new MediaProcessingRequest.Item(2L, "not-a-date", 37.5, 127.0))));

            assertThat(response.items()).extracting(MediaProcessingResponse.Item::status)
                    .containsExactly("UPLOADED", "UPLOADED");
            assertThat(noMeta.getRecordDate()).isEqualTo(MediaFile.UNKNOWN_RECORD_DATE);
            assertThat(noMeta.getLatitude()).isEqualTo(0.0);
            assertThat(noMeta.getLongitude()).isEqualTo(0.0);
            assertThat(badDate.getRecordDate()).isEqualTo(MediaFile.UNKNOWN_RECORD_DATE);
            assertThat(badDate.getLatitude()).isEqualTo(37.5);
            verify(pinPointService).assignPinPoint(any(), eq(trip), eq(0.0), eq(0.0));
        }
    }
}
