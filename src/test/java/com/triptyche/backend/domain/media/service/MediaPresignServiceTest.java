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

import com.triptyche.backend.domain.media.dto.DuplicateCandidateRow;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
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
        return new FileInfo(fileName, null, null, null);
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
            ), false);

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
            ), false);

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
            ), false);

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
                    new PresignedUrlCreateRequest(List.of(file("photo.jpg")), false));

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
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo.JPG")), false);

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }

        @Test
        @DisplayName("확장자 없는 파일명 → tempKey에 .jpg(기본값) 포함")
        void extractExtension_noExtension_defaultsToJpg() {
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo")), false);

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }

        @Test
        @DisplayName("파일명이 '.'으로 끝나는 경우 → tempKey에 .jpg(기본값) 포함")
        void extractExtension_trailingDot_defaultsToJpg() {
            PresignedUrlCreateRequest request = new PresignedUrlCreateRequest(List.of(file("foo.")), false);

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, request);

            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".jpg");
        }
    }

    @Nested
    @DisplayName("issuePutUrls() — 형식·크기 제한과 서명 범위")
    class UploadLimits {

        private static final long MAX = 50L * 1024 * 1024;

        private PresignedUrlCreateRequest single(FileInfo file) {
            return new PresignedUrlCreateRequest(List.of(file), false);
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

            assertRejected(new PresignedUrlCreateRequest(List.of(file("ok.jpg"), file("bad.bmp")), false),
                    ResultCode.UNSUPPORTED_FILE_EXTENSION);
        }

        @Test
        @DisplayName("size = 50MB 통과, 50MB + 1 → FILE_TOO_LARGE")
        void sizeLimit() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse ok = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    single(new FileInfo("a.jpg", "image/jpeg", MAX, null)));
            assertThat(ok.presignedUrls()).hasSize(1);

            assertThatThrownBy(() -> mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    single(new FileInfo("b.jpg", "image/jpeg", MAX + 1, null))))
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
                    new PresignedUrlCreateRequest(List.of(
                            new FileInfo("A.JPG", null, 10L, null),
                            new FileInfo("noext", null, 10L, null)), false));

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
                            new FileInfo("a.heic", null, 10L, null),
                            new FileInfo("b.heic", "", 10L, null),
                            new FileInfo("c.png", "application/octet-stream", 10L, null),
                            new FileInfo("d.jpg", "image/webp", 10L, null)), false));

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
                    single(new FileInfo("a.png", "image/png", 1234L, null)));

            ArgumentCaptor<MediaFile> captor = ArgumentCaptor.forClass(MediaFile.class);
            verify(mediaFileRepository).save(captor.capture());
            assertThat(captor.getValue().getContentType()).isEqualTo("image/png");
            assertThat(captor.getValue().getOriginalSize()).isEqualTo(1234L);
            assertThat(captor.getValue().getMediaType()).isEqualTo("image/webp");

            verify(presignedURLService).generatePresignedPutUrl(
                    eq(response.presignedUrls().get(0).tempKey()), eq(TTL), eq("image/png"), eq(1234L));
        }

        @Test
        @DisplayName("구 앱(fileName만) → contentType·길이 모두 서명하지 않는다(구 앱은 file.type으로 PUT한다)")
        void legacyRequest_signsNothing() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY, single(file("a.heic")));

            verify(presignedURLService).generatePresignedPutUrl(any(), eq(TTL), eq(null), eq(null));
            ArgumentCaptor<MediaFile> captor = ArgumentCaptor.forClass(MediaFile.class);
            verify(mediaFileRepository).save(captor.capture());
            assertThat(captor.getValue().getContentType()).isNull();
            assertThat(captor.getValue().getOriginalSize()).isNull();
            assertThat(response.presignedUrls().get(0).contentType()).isNull();
            assertThat(response.presignedUrls().get(0).tempKey()).endsWith(".heic");
        }

        @Test
        @DisplayName("size만 있고 contentType이 없으면(새 웹의 HEIC) 확장자 표준값을 서명한다")
        void sizeOnly_signsExtensionContentType() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
            stubSaveAssigningIds(1L);
            stubSign();

            mediaPresignService.issuePutUrls(user, TRIP_KEY, single(new FileInfo("a.heic", null, 10L, null)));

            verify(presignedURLService).generatePresignedPutUrl(any(), eq(TTL), eq("image/heic"), eq(10L));
        }
    }

    @Nested
    @DisplayName("issuePutUrls() — 중복 검사")
    class DuplicateCheck {

        private static final long SIZE = 2_000_000L;
        private static final String SHOT = "2025-01-05 12:00:01";
        private static final LocalDateTime SHOT_AT = LocalDateTime.of(2025, 1, 5, 12, 0, 1);

        private FileInfo photo(String name, Long size, String recordDate) {
            return new FileInfo(name, "image/jpeg", size, recordDate);
        }

        private DuplicateCandidateRow candidate(long id, long size, LocalDateTime recordDate) {
            return new DuplicateCandidateRow() {
                @Override
                public Long getMediaFileId() {
                    return id;
                }

                @Override
                public Long getOriginalSize() {
                    return size;
                }

                @Override
                public LocalDateTime getRecordDate() {
                    return recordDate;
                }
            };
        }

        private void stubCandidates(DuplicateCandidateRow... rows) {
            given(mediaFileRepository.findDuplicateCandidates(eq(TRIP_ID), anyCollection(), anyCollection(),
                    anyCollection())).willReturn(List.of(rows));
        }

        private void verifyNoDuplicateQuery() {
            verify(mediaFileRepository, never())
                    .findDuplicateCandidates(any(), anyCollection(), anyCollection(), anyCollection());
        }

        @BeforeEach
        void stubTrip() {
            given(tripAccessGuard.validateAccessibleTripByKey(TRIP_KEY, user)).willReturn(trip);
        }

        @Test
        @DisplayName("같은 여행의 등록 행과 (size, recordDate)가 같음 → duplicate=true, 행·서명 없음")
        void sameAsExisting_duplicate() {
            stubCandidates(candidate(7L, SIZE, SHOT_AT));

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(photo("a.jpg", SIZE, SHOT)), false));

            PresignedUrl item = response.presignedUrls().get(0);
            assertThat(item.duplicate()).isTrue();
            assertThat(item.duplicateOfMediaFileId()).isEqualTo(7L);
            assertThat(item.mediaFileId()).isNull();
            assertThat(item.fileKey()).isNull();
            assertThat(item.tempKey()).isNull();
            assertThat(item.finalKey()).isNull();
            assertThat(item.presignedPutUrl()).isNull();
            verify(mediaFileRepository, never()).save(any());
            verify(presignedURLService, never()).generatePresignedPutUrl(any(), any(Duration.class), any(), any());
        }

        @Test
        @DisplayName("비교 대상은 이 여행의 UPLOADED·PROCESSING·PROCESSED이고, 파일 수와 무관하게 한 번만 조회한다")
        void queriesOnceWithRequestedValues() {
            stubCandidates();
            stubSaveAssigningIds(1L);
            stubSign();

            mediaPresignService.issuePutUrls(user, TRIP_KEY, new PresignedUrlCreateRequest(List.of(
                    photo("a.jpg", SIZE, SHOT),
                    photo("b.jpg", SIZE + 1, "2025-01-05T13:00:00"),
                    photo("c.jpg", SIZE + 2, SHOT)), false));

            verify(mediaFileRepository, times(1)).findDuplicateCandidates(
                    TRIP_ID,
                    Set.of(SIZE, SIZE + 1, SIZE + 2),
                    Set.of(SHOT_AT, LocalDateTime.of(2025, 1, 5, 13, 0, 0)),
                    Set.of(ProcessingStatus.UPLOADED, ProcessingStatus.PROCESSING, ProcessingStatus.PROCESSED));
        }

        @Test
        @DisplayName("크기만 같음 / 날짜만 같음(교차 후보) → 중복 아님")
        void crossCandidates_notDuplicate() {
            LocalDateTime otherShot = LocalDateTime.of(2025, 1, 5, 13, 0, 0);
            // 요청 쌍: (SIZE, SHOT_AT), (SIZE + 1, otherShot). 후보: 크기만 같은 행, 날짜만 같은 행.
            stubCandidates(candidate(7L, SIZE, otherShot), candidate(8L, SIZE + 1, SHOT_AT));
            stubSaveAssigningIds(100L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            photo("a.jpg", SIZE, SHOT),
                            photo("b.jpg", SIZE + 1, "2025-01-05 13:00:00")), false));

            assertThat(response.presignedUrls()).extracting(PresignedUrl::duplicate).containsExactly(false, false);
            verify(mediaFileRepository, times(2)).save(any());
        }

        @Test
        @DisplayName("recordDate가 1980 기본값 → 검사 생략")
        void defaultDate_skipped() {
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(photo("a.jpg", SIZE, "1980-01-01 00:00:00")), false));

            assertThat(response.presignedUrls().get(0).duplicate()).isFalse();
            verifyNoDuplicateQuery();
        }

        @Test
        @DisplayName("size 또는 recordDate 없음 → 검사 생략, 기존 동작")
        void missingSizeOrDate_skipped() {
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            photo("a.jpg", null, SHOT),
                            photo("b.jpg", SIZE, null),
                            file("legacy.jpg")), false));

            assertThat(response.presignedUrls()).hasSize(3);
            assertThat(response.presignedUrls()).extracting(PresignedUrl::duplicate)
                    .containsExactly(false, false, false);
            assertThat(response.presignedUrls()).allSatisfy(u -> assertThat(u.presignedPutUrl()).isNotNull());
            verifyNoDuplicateQuery();
        }

        @Test
        @DisplayName("recordDate 파싱 실패 → 400이 아니라 값 없음으로 보고 검사 생략")
        void unparsableDate_skipped() {
            stubSaveAssigningIds(1L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(photo("a.jpg", SIZE, "2025:01:05 12:00:01")), false));

            assertThat(response.presignedUrls().get(0).duplicate()).isFalse();
            verifyNoDuplicateQuery();
        }

        @Test
        @DisplayName("같은 요청 안 중복 → 뒤 항목만 duplicate=true, duplicateOfMediaFileId는 앞 항목의 새 행 id")
        void inRequestDuplicate_laterMarked() {
            stubCandidates();
            stubSaveAssigningIds(100L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            photo("a.jpg", SIZE, SHOT),
                            photo("a-copy.jpg", SIZE, "2025-01-05T12:00:01")), false));

            PresignedUrl first = response.presignedUrls().get(0);
            PresignedUrl second = response.presignedUrls().get(1);
            assertThat(first.duplicate()).isFalse();
            assertThat(first.mediaFileId()).isEqualTo(100L);
            assertThat(second.duplicate()).isTrue();
            assertThat(second.duplicateOfMediaFileId()).isEqualTo(100L);
            assertThat(second.mediaFileId()).isNull();
            verify(mediaFileRepository, times(1)).save(any());
        }

        @Test
        @DisplayName("allowDuplicates=true → 검사 없이 전부 발급")
        void allowDuplicates_issuesAll() {
            stubSaveAssigningIds(100L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            photo("a.jpg", SIZE, SHOT),
                            photo("a-copy.jpg", SIZE, SHOT)), true));

            assertThat(response.presignedUrls()).extracting(PresignedUrl::duplicate).containsExactly(false, false);
            assertThat(response.presignedUrls()).extracting(PresignedUrl::mediaFileId).containsExactly(100L, 101L);
            verifyNoDuplicateQuery();
        }

        @Test
        @DisplayName("중복이 가운데 있어도 응답 길이·순서는 요청과 같다")
        void duplicateInMiddle_keepsLengthAndOrder() {
            stubCandidates(candidate(7L, SIZE, SHOT_AT));
            stubSaveAssigningIds(100L);
            stubSign();

            PresignedUrlResponse response = mediaPresignService.issuePutUrls(user, TRIP_KEY,
                    new PresignedUrlCreateRequest(List.of(
                            photo("first.jpg", SIZE + 1, SHOT),
                            photo("dup.jpg", SIZE, SHOT),
                            photo("last.png", SIZE + 2, SHOT)), false));

            assertThat(response.presignedUrls()).hasSize(3);
            assertThat(response.presignedUrls()).extracting(PresignedUrl::duplicate)
                    .containsExactly(false, true, false);
            assertThat(response.presignedUrls()).extracting(PresignedUrl::mediaFileId)
                    .containsExactly(100L, null, 101L);
            assertThat(response.presignedUrls().get(1).duplicateOfMediaFileId()).isEqualTo(7L);
            assertThat(response.presignedUrls().get(2).tempKey()).endsWith(".png");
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
