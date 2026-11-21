package com.triptyche.backend.domain.media.service;

import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest;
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
import com.triptyche.backend.global.s3.S3KeyResolver;
import com.triptyche.backend.global.util.DateFormatter;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MediaPresignService {

    private static final Duration PRESIGNED_URL_TTL = Duration.ofMinutes(10);

    // 날짜 없음 기본값(MediaQueryService.DEFAULT_INVALID_DATE와 같다). 스크린샷·편집본끼리 오탐하므로 검사하지 않는다.
    private static final LocalDateTime DEFAULT_INVALID_DATE = LocalDateTime.of(1980, 1, 1, 0, 0, 0);

    // 중복 비교 대상. 미등록(null)은 곧 고아가 될 수 있고, FAILED는 다시 올릴 수 있어야 해서 뺀다.
    private static final Set<ProcessingStatus> DUPLICATE_TARGET_STATUSES =
            EnumSet.of(ProcessingStatus.UPLOADED, ProcessingStatus.PROCESSING, ProcessingStatus.PROCESSED);

    private final TripAccessGuard tripAccessGuard;
    private final PresignedURLService presignedURLService;
    private final MediaFileRepository mediaFileRepository;

    @Transactional
    public PresignedUrlResponse issuePutUrls(User user, String tripKey, PresignedUrlCreateRequest request) {
        Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);

        // 하나라도 규칙에 어긋나면 행을 만들기 전에 요청 전체를 거부한다.
        request.files().forEach(MediaUploadPolicy::validate);

        // 파일마다 중복 판정 키. 검사하지 않는 파일은 null.
        List<DuplicateKey> keys = request.files().stream()
                .map(file -> request.allowDuplicates() ? null : DuplicateKey.of(file))
                .toList();
        // 키 → 같은 사진으로 보는 행 id. 기존 행으로 시작하고, 이번 요청에서 만든 행을 더해 요청 안 중복도 잡는다.
        Map<DuplicateKey, Long> seen = findExistingDuplicates(trip, keys);

        // 응답은 요청과 같은 길이·같은 순서다. 프론트가 인덱스로 짝짓는다.
        List<PresignedUrl> presignedUrls = new ArrayList<>();
        for (int i = 0; i < request.files().size(); i++) {
            PresignedUrlCreateRequest.FileInfo file = request.files().get(i);
            DuplicateKey key = keys.get(i);

            Long duplicateOf = key == null ? null : seen.get(key);
            if (duplicateOf != null) {
                presignedUrls.add(new PresignedUrl(null, null, null, null, null, null, null, true, duplicateOf));
                continue;
            }

            String uuid = UUID.randomUUID().toString();
            String extension = MediaUploadPolicy.extensionOf(file.fileName());
            String tempKey = S3KeyResolver.buildTempKey(trip.getTripId(), uuid, extension);
            String finalKey = S3KeyResolver.buildFinalKey(trip.getTripId(), uuid);

            MediaFile mf = MediaFile.builder()
                    .trip(trip)
                    .mediaType("image/webp")
                    .mediaKey(finalKey)
                    .tempKey(tempKey)
                    .finalKey(finalKey)
                    .contentType(MediaUploadPolicy.resolveContentType(extension, file.contentType()))
                    .originalSize(file.size())
                    .build();
            MediaFile saved = mediaFileRepository.save(mf);
            if (key != null) {
                seen.put(key, saved.getMediaFileId());
            }
            presignedUrls.add(sign(saved));
        }

        return new PresignedUrlResponse(presignedUrls);
    }

    /**
     * 아직 처리 요청 전인 행의 tempKey로 PUT URL을 다시 서명한다. 새 행을 만들지 않고 키도 바꾸지 않는다.
     */
    @Transactional(readOnly = true)
    public PresignedUrlRenewResponse renewPutUrls(User user, String tripKey, PresignedUrlRenewRequest request) {
        Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);

        List<Long> ids = request.mediaFileIds().stream().distinct().toList();
        Map<Long, MediaFile> byId = mediaFileRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(MediaFile::getMediaFileId, Function.identity()));

        byId.values().forEach(mf -> {
            if (!mf.getTrip().getTripId().equals(trip.getTripId())) {
                throw new CustomException(ResultCode.ACCESS_DENIED);
            }
        });

        List<PresignedUrl> presignedUrls = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (Long id : ids) {
            MediaFile mf = byId.get(id);
            if (mf == null) {
                skipped.add(new Skipped(id, PresignedUrlRenewResponse.NOT_FOUND));
            } else if (mf.getProcessingStatus() != null || mf.getTempKey() == null) {
                // tempKey가 없는 행은 v1·시드로 이미 등록된 행이다.
                skipped.add(new Skipped(id, PresignedUrlRenewResponse.ALREADY_REGISTERED));
            } else {
                presignedUrls.add(sign(mf));
            }
        }

        return new PresignedUrlRenewResponse(presignedUrls, skipped);
    }

    /**
     * 같은 여행의 등록된 행 중 (originalSize, recordDate)가 같은 행을 요청 전체에 대해 한 번의 쿼리로 찾는다.
     * 최선 노력 검사다. 동시에 들어온 두 presign이 같은 사진을 둘 다 통과시키는 경우는 막지 않는다.
     */
    private Map<DuplicateKey, Long> findExistingDuplicates(Trip trip, List<DuplicateKey> keys) {
        Map<DuplicateKey, Long> existing = new HashMap<>();
        Set<DuplicateKey> wanted = keys.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (wanted.isEmpty()) {
            return existing;
        }
        Set<Long> sizes = wanted.stream().map(DuplicateKey::size).collect(Collectors.toSet());
        Set<LocalDateTime> recordDates = wanted.stream().map(DuplicateKey::recordDate).collect(Collectors.toSet());

        // sizes × recordDates 교차 후보 중 요청한 쌍과 맞는 것만 남긴다. 같은 쌍이 여럿이면 가장 먼저 만든 행.
        mediaFileRepository.findDuplicateCandidates(trip.getTripId(), sizes, recordDates, DUPLICATE_TARGET_STATUSES)
                .forEach(row -> {
                    DuplicateKey key = new DuplicateKey(row.getOriginalSize(), row.getRecordDate());
                    if (wanted.contains(key)) {
                        existing.merge(key, row.getMediaFileId(), Math::min);
                    }
                });
        return existing;
    }

    /**
     * 행에 저장된 contentType·originalSize를 서명에 묶는다. 발급과 재서명이 같은 값으로 서명하도록 이 경로 하나만 쓴다.
     * 값이 null인 행(이전 업로드·구 앱)은 그 항목을 서명에서 뺀다.
     */
    private PresignedUrl sign(MediaFile mf) {
        PresignedPut put = presignedURLService.generatePresignedPutUrl(
                mf.getTempKey(), PRESIGNED_URL_TTL, mf.getContentType(), mf.getOriginalSize());
        String expiresAt = put.expiresAt().truncatedTo(ChronoUnit.SECONDS).toString();
        return new PresignedUrl(mf.getMediaFileId(), mf.getTempKey(), mf.getTempKey(), mf.getFinalKey(),
                put.url(), expiresAt, mf.getContentType(), false, null);
    }

    /** 같은 여행에서 이 쌍이 같으면 같은 사진으로 본다. 파일명은 공유·재저장 때 바뀌므로 쓰지 않는다. */
    private record DuplicateKey(Long size, LocalDateTime recordDate) {

        /** size와 recordDate가 둘 다 있어야 검사한다. 날짜를 읽지 못했거나 1980 기본값이면 검사하지 않는다(null). */
        static DuplicateKey of(PresignedUrlCreateRequest.FileInfo file) {
            if (file.size() == null || file.recordDate() == null) {
                return null;
            }
            LocalDateTime recordDate;
            try {
                recordDate = DateFormatter.convertToLocalDateTime(file.recordDate());
            } catch (DateTimeParseException e) {
                return null;
            }
            return DEFAULT_INVALID_DATE.equals(recordDate) ? null : new DuplicateKey(file.size(), recordDate);
        }
    }
}
