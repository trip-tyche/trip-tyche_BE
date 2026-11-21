package com.triptyche.backend.domain.media.service;

import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse.Skipped;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse.PresignedUrl;
import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.media.repository.MediaFileRepository;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.service.TripAccessGuard;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.s3.PresignedURLService;
import com.triptyche.backend.global.s3.PresignedURLService.PresignedPut;
import com.triptyche.backend.global.s3.S3KeyResolver;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    private final TripAccessGuard tripAccessGuard;
    private final PresignedURLService presignedURLService;
    private final MediaFileRepository mediaFileRepository;

    @Transactional
    public PresignedUrlResponse issuePutUrls(User user, String tripKey, PresignedUrlCreateRequest request) {
        Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);

        // 하나라도 규칙에 어긋나면 행을 만들기 전에 요청 전체를 거부한다.
        request.files().forEach(MediaUploadPolicy::validate);

        List<PresignedUrl> presignedUrls = request.files().stream()
                .map(file -> {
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
                    return sign(mediaFileRepository.save(mf));
                })
                .toList();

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
     * 행에 저장된 contentType·originalSize를 서명에 묶는다. 발급과 재서명이 같은 값으로 서명하도록 이 경로 하나만 쓴다.
     * 값이 null인 행(이전 업로드·구 앱)은 그 항목을 서명에서 뺀다.
     */
    private PresignedUrl sign(MediaFile mf) {
        PresignedPut put = presignedURLService.generatePresignedPutUrl(
                mf.getTempKey(), PRESIGNED_URL_TTL, mf.getContentType(), mf.getOriginalSize());
        String expiresAt = put.expiresAt().truncatedTo(ChronoUnit.SECONDS).toString();
        return new PresignedUrl(mf.getMediaFileId(), mf.getTempKey(), mf.getTempKey(), mf.getFinalKey(),
                put.url(), expiresAt, mf.getContentType());
    }
}
