package com.triptyche.backend.domain.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest.FileInfo;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse.Skipped;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse.PresignedUrl;
import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.media.model.ProcessingStatus;
import com.triptyche.backend.domain.media.repository.MediaFileRepository;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.service.TripAccessGuard;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.s3.PresignedURLService;
import com.triptyche.backend.global.s3.PresignedURLService.PresignedPut;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class MediaPresignServiceTest {

    @Mock
    private TripAccessGuard tripAccessGuard;

    @Mock
    private PresignedURLService presignedURLService;

    @Mock
    private MediaFileRepository mediaFileRepository;

    @InjectMocks
    private MediaPresignService mediaPresignService;

    private static final String TRIP_KEY = "TRIP-KEY-001";
    private static final Long TRIP_ID = 42L;
    private static final Duration TTL = Duration.ofMinutes(10);
    // presigner가 돌려주는 만료 시각(서명 시각 + TTL). 밀리초는 응답에서 잘린다.
    private static final Instant EXPIRES_AT = Instant.parse("2026-11-21T03:10:00.789Z");

    private User user;
    private Trip trip;

    @BeforeEach
    void setUp() {
        user = User.builder()
                .userId(10L)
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

    /** JPA처럼 넘겨받은 엔티티에 id를 채워 그대로 돌려준다. */
    private void stubSaveAssigningIds(long firstId) {
        AtomicLong idSeq = new AtomicLong(firstId);
        given(mediaFileRepository.save(any(MediaFile.class))).willAnswer(inv -> {
            MediaFile mf = inv.getArgument(0);
            ReflectionTestUtils.setField(mf, "mediaFileId", idSeq.getAndIncrement());
            return mf;
        });
    }

    private static FileInfo file(String fileName) {
        return new FileInfo(fileName, null, null);
    }

    private void stubSign() {
        given(presignedURLService.generatePresignedPutUrl(any(), any(Duration.class), any(), any()))
                .willAnswer(inv -> new PresignedPut("https://s3.example.com/put?key=" + inv.getArgument(0), EXPIRES_AT));
    }

    @Nested
    @DisplayName("issuePutUrls()")
    class IssuePutUrls {

        @Test
        @DisplayName("N개 파일에 대해 tempKey/finalKey 다른 UUID로 생성, 응답 N건 반환")
        void issuePutUrls_multipleFiles_returnsNResults() {
            // given
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(100L);
            stubSign();

            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(
                    file("photo1.jpg"),
                    file("photo2.PNG")
            ));

            // when
            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            // then
            assertThat(response.presignedUrls()).hasSize(2);

            PresignedUrl first = response.presignedUrls().get(0);
            PresignedUrl second = response.presignedUrls().get(1);

            assertThat(first.tempKey()).isNotEqualTo(second.tempKey());
            assertThat(first.finalKey()).isNotEqualTo(second.finalKey());

            // fileKey == tempKey (backward compat)
            assertThat(first.fileKey()).isEqualTo(first.tempKey());
            assertThat(second.fileKey()).isEqualTo(second.tempKey());

            assertThat(first.tempKey()).startsWith("temp/");
            assertThat(first.finalKey()).startsWith("processed/");
            assertThat(first.finalKey()).endsWith(".webp");

            assertThat(first.presignedPutUrl()).contains(first.tempKey());

            assertThat(first.mediaFileId()).isNotNull();
            assertThat(second.mediaFileId()).isNotNull();
            assertThat(first.mediaFileId()).isNotEqualTo(second.mediaFileId());
        }

        @Test
        @DisplayName("mediaFileRepository.save()가 N회 호출되고 저장된 MediaFile의 필드가 올바르다")
        void issuePutUrls_savesMediaFileWithCorrectFields() {
            // given
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(
                    file("img.jpg"),
                    file("img2.jpg"),
                    file("img3.jpg")
            ));

            // when
            mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            // then: save called 3 times
            ArgumentCaptor<MediaFile> captor = ArgumentCaptor.forClass(MediaFile.class);
            verify(mediaFileRepository, times(3)).save(captor.capture());

            List<MediaFile> saved = captor.getAllValues();
            for (MediaFile mf : saved) {
                assertThat(mf.getTrip()).isEqualTo(trip);
                assertThat(mf.getMediaType()).isEqualTo("image/webp");
                assertThat(mf.getTempKey()).startsWith("temp/" + TRIP_ID + "/");
                assertThat(mf.getFinalKey()).startsWith("processed/" + TRIP_ID + "/");
                assertThat(mf.getFinalKey()).endsWith(".webp");
                assertThat(mf.getMediaKey()).isEqualTo(mf.getFinalKey());
                // pinPoint is null (not set at presign time)
                assertThat(mf.getPinPoint()).isNull();
            }
        }

        @Test
        @DisplayName("presignedURLService.generatePresignedPutUrl이 tempKey로 호출된다")
        void issuePutUrls_callsPresignedUrlServiceWithTempKey() {
            // given
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(
                    file("photo.jpg")
            ));

            // when
            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            // then
            String usedTempKey = response.presignedUrls().get(0).tempKey();
            verify(presignedURLService).generatePresignedPutUrl(eq(usedTempKey), eq(TTL), any(), any());
        }

        @Test
        @DisplayName("expiresAt은 서명 결과의 만료 시각(서명 시각 + TTL)을 UTC ISO-8601 초 단위로 싣는다")
        void issuePutUrls_expiresAtFromSignature() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(file("photo.jpg"))));

            assertThat(response.presignedUrls().get(0).expiresAt()).isEqualTo("2026-11-21T03:10:00Z");
        }
    }

    @Nested
    @DisplayName("확장자 추출(MediaUploadPolicy.extensionOf) — issuePutUrls 통합 검증")
    class ExtractExtension {

        @BeforeEach
        void stubCommon() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();
        }

        @Test
        @DisplayName("foo.JPG → tempKey에 .jpg 포함")
        void extractExtension_uppercaseJpg_normalized() {
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo.JPG")));

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }

        @Test
        @DisplayName("확장자 없는 파일명 → tempKey에 .jpg(기본값) 포함")
        void extractExtension_noExtension_defaultsToJpg() {
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo")));

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }

        @Test
        @DisplayName("파일명이 '.'으로 끝나는 경우 → tempKey에 .jpg(기본값) 포함")
        void extractExtension_trailingDot_defaultsToJpg() {
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo.")));

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }
    }

    @Nested
    @DisplayName("issuePutUrls() — 형식·크기 제한과 서명 범위")
    class UploadLimits {

        private static final long MAX = 50L * 1024 * 1024;

        private PresignedUrlCreateRequest single(FileInfo file) {
            return new PresignedUrlCreateRequest(List.of(file));
        }

        private void assertRejected(PresignedUrlCreateRequest request, ResultCode code) {
            assertThatThrownBy(() -> mediaPresignService.issuePutUrls(user, TRIP_KEY, request))
                    .isInstanceOf(CustomException.class)
                    .extracting("resultCode")
                    .isEqualTo(code);
            verify(mediaFileRepository, never()).save(any());
            verify(presignedURLService, never()).generatePresignedPutUrl(any(), any(Duration.class), any(), any());
        }

        @Test
        @DisplayName("허용 밖 확장자(a.gif) → UNSUPPORTED_FILE_EXTENSION, 행·서명 없음")
        void gif_rejected() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);

            assertRejected(single(file("a.gif")), ResultCode.UNSUPPORTED_FILE_EXTENSION);
        }

        @Test
        @DisplayName("경로가 섞인 확장자(a.b/../c) → UNSUPPORTED_FILE_EXTENSION")
        void pathInExtension_rejected() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);

            assertRejected(single(file("a.b/../c")), ResultCode.UNSUPPORTED_FILE_EXTENSION);
        }

        @Test
        @DisplayName("한 파일만 어긋나도 요청 전체를 거부한다")
        void oneBadFile_rejectsWholeRequest() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);

            assertRejected(new PresignedUrlCreateRequest(List.of(file("ok.jpg"), file("bad.bmp"))),
                    ResultCode.UNSUPPORTED_FILE_EXTENSION);
        }

        @Test
        @DisplayName("size = 50MB 통과, 50MB + 1 → FILE_TOO_LARGE")
        void sizeLimit() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse ok = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    single(new FileInfo("a.jpg", "image/jpeg", MAX)));
            assertThat(ok.presignedUrls()).hasSize(1);

            assertThatThrownBy(() -> mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    single(new FileInfo("b.jpg", "image/jpeg", MAX + 1))))
                    .isInstanceOf(CustomException.class)
                    .extracting("resultCode")
                    .isEqualTo(ResultCode.FILE_TOO_LARGE);
        }

        @Test
        @DisplayName(".JPG 대문자 → image/jpeg, 확장자 없음 → jpg·image/jpeg")
        void uppercaseAndNoExtension() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(file("A.JPG"), file("noext"))));

            assertThat(response.presignedUrls()).extracting(PresignedUrl::contentType)
                    .containsExactly("image/jpeg", "image/jpeg");
            assertThat(response.presignedUrls().get(1).tempKey()).endsWith(".jpg");
        }

        @Test
        @DisplayName("contentType 비어 있음·허용 밖 → 확장자 표준값, 허용 값 → 그 값")
        void contentTypeResolution() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            new FileInfo("a.heic", null, 10L),
                            new FileInfo("b.heic", "", 10L),
                            new FileInfo("c.png", "application/octet-stream", 10L),
                            new FileInfo("d.jpg", "image/webp", 10L))));

            assertThat(response.presignedUrls()).extracting(PresignedUrl::contentType)
                    .containsExactly("image/heic", "image/heic", "image/png", "image/webp");
        }

        @Test
        @DisplayName("저장된 행에 contentType·originalSize가 들어가고, 같은 값으로 서명한다")
        void storesAndSignsTypeAndSize() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    single(new FileInfo("a.png", "image/png", 1234L)));

            ArgumentCaptor<MediaFile> captor = ArgumentCaptor.forClass(MediaFile.class);
            verify(mediaFileRepository).save(captor.capture());
            assertThat(captor.getValue().getContentType()).isEqualTo("image/png");
            assertThat(captor.getValue().getOriginalSize()).isEqualTo(1234L);
            assertThat(captor.getValue().getMediaType()).isEqualTo("image/webp");

            verify(presignedURLService).generatePresignedPutUrl(
                    eq(response.presignedUrls().get(0).tempKey()), eq(TTL), eq("image/png"), eq(1234L));
        }

        @Test
        @DisplayName("구 앱(fileName만) → 길이는 서명하지 않고 contentType은 확장자 표준값")
        void legacyRequest_noLengthSigned() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            mediaPresignService.issuePutUrls(user, TRIP_KEY, single(file("a.jpeg")));

            verify(presignedURLService).generatePresignedPutUrl(any(), eq(TTL), eq("image/jpeg"), eq(null));
        }
    }

    @Nested
    @DisplayName("renewPutUrls()")
    class RenewPutUrls {

        private MediaFile row(Long id, Trip t, ProcessingStatus status) {
            return MediaFile.builder()
                    .mediaFileId(id)
                    .trip(t)
                    .mediaType("image/webp")
                    .mediaKey("processed/" + t.getTripId() + "/u" + id + ".webp")
                    .tempKey("temp/" + t.getTripId() + "/u" + id + ".jpg")
                    .finalKey("processed/" + t.getTripId() + "/u" + id + ".webp")
                    .processingStatus(status)
                    .build();
        }

        @BeforeEach
        void stubTrip() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
        }

        @Test
        @DisplayName("미등록 행 2개 → 같은 키로 2건 재서명, 새 행 저장 없음")
        void renew_unregisteredRows_resignsSameKeys() {
            MediaFile a = row(101L, trip, null);
            MediaFile b = row(102L, trip, null);
            given(mediaFileRepository.findAllById(List.of(101L, 102L))).willReturn(List.of(a, b));
            stubSign();

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L, 102L)));

            assertThat(response.presignedUrls()).hasSize(2);
            assertThat(response.skipped()).isEmpty();
            PresignedUrl first = response.presignedUrls().get(0);
            assertThat(first.mediaFileId()).isEqualTo(101L);
            assertThat(first.tempKey()).isEqualTo(a.getTempKey());
            assertThat(first.fileKey()).isEqualTo(a.getTempKey());
            assertThat(first.finalKey()).isEqualTo(a.getFinalKey());
            assertThat(first.presignedPutUrl()).contains(a.getTempKey());
            assertThat(first.expiresAt()).isEqualTo("2026-11-21T03:10:00Z");
            assertThat(response.presignedUrls().get(1).tempKey()).isEqualTo(b.getTempKey());
            assertThat(a.getTempKey()).isEqualTo("temp/42/u101.jpg");

            verify(mediaFileRepository, never()).save(any());
            verify(mediaFileRepository, never()).saveAll(anyCollection());
            verify(presignedURLService, times(2)).generatePresignedPutUrl(any(), eq(TTL), any(), any());
        }

        @Test
        @DisplayName("UPLOADED 행 → skipped에 ALREADY_REGISTERED, 서명 없음")
        void renew_uploadedRow_skippedAlreadyRegistered() {
            given(mediaFileRepository.findAllById(List.of(101L)))
                    .willReturn(List.of(row(101L, trip, ProcessingStatus.UPLOADED)));

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L)));

            assertThat(response.presignedUrls()).isEmpty();
            assertThat(response.skipped()).containsExactly(
                    new Skipped(101L, PresignedUrlRenewResponse.ALREADY_REGISTERED));
            verify(presignedURLService, never()).generatePresignedPutUrl(any(), any(Duration.class), any(), any());
        }

        @Test
        @DisplayName("tempKey 없는 v1 행 → skipped에 ALREADY_REGISTERED")
        void renew_legacyRow_skippedAlreadyRegistered() {
            MediaFile legacy = MediaFile.builder()
                    .mediaFileId(101L)
                    .trip(trip)
                    .mediaKey("originals/TRIP/a.jpg")
                    .build();
            given(mediaFileRepository.findAllById(List.of(101L))).willReturn(List.of(legacy));

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L)));

            assertThat(response.skipped()).containsExactly(
                    new Skipped(101L, PresignedUrlRenewResponse.ALREADY_REGISTERED));
        }

        @Test
        @DisplayName("없는 id → skipped에 NOT_FOUND, 나머지 id는 정상 발급")
        void renew_missingId_skippedNotFoundOthersIssued() {
            given(mediaFileRepository.findAllById(List.of(101L, 999L)))
                    .willReturn(List.of(row(101L, trip, null)));
            stubSign();

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L, 999L)));

            assertThat(response.presignedUrls()).extracting(PresignedUrl::mediaFileId).containsExactly(101L);
            assertThat(response.skipped()).containsExactly(
                    new Skipped(999L, PresignedUrlRenewResponse.NOT_FOUND));
        }

        @Test
        @DisplayName("다른 여행 행이 섞이면 → 요청 전체 ACCESS_DENIED, 서명 없음")
        void renew_otherTripRow_accessDenied() {
            Trip otherTrip = Trip.builder().tripId(99L).tripTitle("남의 여행").user(user).build();
            given(mediaFileRepository.findAllById(List.of(101L, 201L)))
                    .willReturn(List.of(row(101L, trip, null), row(201L, otherTrip, null)));

            assertThatThrownBy(() -> mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L, 201L))))
                    .isInstanceOf(CustomException.class)
                    .extracting("resultCode")
                    .isEqualTo(ResultCode.ACCESS_DENIED);
            verify(presignedURLService, never()).generatePresignedPutUrl(any(), any(Duration.class), any(), any());
        }

        @Test
        @DisplayName("재서명은 행에 저장된 contentType·originalSize로 서명한다(없으면 뺀다)")
        void renew_usesStoredTypeAndSize() {
            MediaFile withMeta = MediaFile.builder()
                    .mediaFileId(101L)
                    .trip(trip)
                    .mediaKey("processed/42/u101.webp")
                    .tempKey("temp/42/u101.png")
                    .finalKey("processed/42/u101.webp")
                    .contentType("image/png")
                    .originalSize(1234L)
                    .build();
            MediaFile old = row(102L, trip, null);
            given(mediaFileRepository.findAllById(List.of(101L, 102L))).willReturn(List.of(withMeta, old));
            stubSign();

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L, 102L)));

            verify(presignedURLService).generatePresignedPutUrl("temp/42/u101.png", TTL, "image/png", 1234L);
            verify(presignedURLService).generatePresignedPutUrl("temp/42/u102.jpg", TTL, null, null);
            assertThat(response.presignedUrls()).extracting(PresignedUrl::contentType)
                    .containsExactly("image/png", null);
        }

        @Test
        @DisplayName("요청 안의 같은 id는 한 번만 서명한다")
        void renew_duplicateIds_signedOnce() {
            given(mediaFileRepository.findAllById(List.of(101L))).willReturn(List.of(row(101L, trip, null)));
            stubSign();

            PresignedUrlRenewResponse response = mediaPresignService.renewPutUrls(user, TRIP_KEY,
                    new PresignedUrlRenewRequest(List.of(101L, 101L)));

            assertThat(response.presignedUrls()).hasSize(1);
            verify(presignedURLService, times(1)).generatePresignedPutUrl(any(), any(Duration.class), any(), any());
        }
    }
}
