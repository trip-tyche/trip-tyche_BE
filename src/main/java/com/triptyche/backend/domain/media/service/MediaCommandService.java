package com.triptyche.backend.domain.media.service;

import com.triptyche.backend.domain.media.dto.MediaBatchDeleteRequest;
import com.triptyche.backend.domain.media.dto.MediaBatchEditRequest;
import com.triptyche.backend.domain.media.dto.MediaLocationEditRequest;
import com.triptyche.backend.domain.media.dto.MediaUploadRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingResponse;
import com.triptyche.backend.domain.media.dto.MediaReprocessRequest;
import com.triptyche.backend.domain.media.dto.UploadStatusResponse;
import com.triptyche.backend.domain.media.event.MediaFileAddedEvent;
import com.triptyche.backend.domain.media.event.MediaFileDeletedEvent;
import com.triptyche.backend.domain.media.event.MediaFileLocationUpdatedEvent;
import com.triptyche.backend.domain.media.event.MediaFileRegisteredEvent;
import com.triptyche.backend.domain.media.event.MediaFileUpdatedEvent;
import com.triptyche.backend.domain.media.event.MediaFileZeroLocationCacheRequestedEvent;
import com.triptyche.backend.domain.media.event.MediaFilesS3DeleteRequestedEvent;
import com.triptyche.backend.domain.media.event.MediaLocationCacheEvictRequestedEvent;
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
import com.triptyche.backend.global.util.DateFormatter;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class MediaCommandService {

  private final MediaFileRepository mediaFileRepository;
  private final PinPointService pinPointService;
  private final S3KeyResolver s3KeyResolver;
  private final TripAccessGuard tripAccessGuard;
  private final ApplicationEventPublisher eventPublisher;
  private final S3UploadService s3UploadService;

  @Transactional
  public void processAndSaveMetadataBatch(User user, String tripKey, List<MediaUploadRequest> files) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);

    boolean isOwner = trip.isOwner(user);

    // fileKey 형식은 dedup 이전에 검증 (잘못된 키가 섞여 들어오면 빠르게 거부).
    files.forEach(file -> {
      if (!S3KeyResolver.isOriginalKey(file.fileKey())) {
        throw new CustomException(ResultCode.INVALID_FILE_KEY);
      }
    });

    // 동일 tripKey로 metadata POST가 반복돼도 같은 fileKey가 중복 저장되지 않도록 사전 dedup.
    // UNIQUE 인덱스(uq_media_file_trip_id_media_key)와 함께 idempotent 등록을 보장.
    Set<String> incomingKeys = files.stream()
            .map(MediaUploadRequest::fileKey)
            .collect(Collectors.toSet());
    Set<String> existingKeys = incomingKeys.isEmpty()
            ? Set.of()
            : new HashSet<>(mediaFileRepository.findExistingMediaKeys(trip.getTripId(), incomingKeys));

    List<MediaUploadRequest> newFiles = files.stream()
            .filter(f -> !existingKeys.contains(f.fileKey()))
            .toList();

    if (newFiles.isEmpty()) {
      // 모든 fileKey가 이미 등록된 상태 → 새 INSERT/이벤트 없이 조용히 성공 처리(완전 idempotent).
      return;
    }

    List<PinPoint> existingPinPoints = pinPointService.findAllByTripId(trip.getTripId());

    List<MediaFile> mediaFiles = newFiles.stream()
            .map(file -> {
              LocalDateTime recordDateTime = DateFormatter.convertToLocalDateTime(file.recordDate());
              PinPoint pinPoint = pinPointService.assignPinPoint(
                      existingPinPoints, trip, file.latitude(), file.longitude());
              return MediaFile.builder()
                      .trip(trip)
                      .pinPoint(pinPoint)
                      .mediaType("image/webp")
                      .mediaLink(s3KeyResolver.buildUrl(file.fileKey()))
                      .mediaKey(file.fileKey())
                      .recordDate(recordDateTime)
                      .latitude(file.latitude())
                      .longitude(file.longitude())
                      .build();
            })
            .toList();
    List<MediaFile> savedMediaFiles = mediaFileRepository.saveAll(mediaFiles);

    savedMediaFiles.forEach(mediaFile ->
            eventPublisher.publishEvent(
                    MediaFileRegisteredEvent.v1(mediaFile.getMediaFileId(), mediaFile.getMediaKey()))
    );

    // Redis 처리 (위치 0.0인 파일들만) — DB 커밋 완료 후 이벤트로 처리
    savedMediaFiles.stream()
            .filter(mf -> mf.getLatitude() == 0.0 && mf.getLongitude() == 0.0)
            .forEach(mf -> eventPublisher.publishEvent(new MediaFileZeroLocationCacheRequestedEvent(
                    trip.getTripId(),
                    mf.getMediaFileId(),
                    mf.getMediaLink(),
                    mf.getRecordDate().toString()
            )));

    eventPublisher.publishEvent(new MediaFileAddedEvent(
            trip.getTripId(),
            trip.getTripTitle(),
            trip.getTripKey(),
            trip.getUser().getUserId(),
            user.getUserId(),
            user.getUserNickName(),
            isOwner,
            savedMediaFiles.size()));
  }

  @Transactional
  public int updateMultipleMediaFiles(User user, String tripKey, MediaBatchEditRequest request) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);
    Long actorId = user.getUserId();
    String actorNickname = user.getUserNickName();
    boolean isOwner = trip.isOwner(user);

    List<PinPoint> existingPinPoints = pinPointService.findAllByTripId(trip.getTripId());

    List<Long> mediaFileIds = request.mediaFiles().stream()
            .map(MediaBatchEditRequest.MediaFileUpdateRequest::mediaFileId)
            .toList();

    // 다른 여행의 사진 id가 섞이면 ACCESS_DENIED. 접근 가능한 여행 하나로 남의 사진을 고치지 못하게 한다.
    Map<Long, MediaFile> mediaFileMap = MediaFileRows.byIdInTrip(mediaFileRepository.findAllById(mediaFileIds), trip);

    if (mediaFileMap.size() != mediaFileIds.size()) {
      throw new CustomException(ResultCode.MEDIA_FILE_NOT_FOUND);
    }

    List<MediaFile> updatedMediaFiles = request.mediaFiles().stream()
            .map(fileUpdate -> {
              MediaFile mf = mediaFileMap.get(fileUpdate.mediaFileId());
              PinPoint pinPoint = pinPointService.assignPinPoint(
                      existingPinPoints, trip, fileUpdate.latitude(), fileUpdate.longitude());
              mf.updateRecordDate(fileUpdate.recordDate());
              mf.updateLocation(fileUpdate.latitude(), fileUpdate.longitude(), pinPoint);
              return mf;
            })
            .toList();

    eventPublisher.publishEvent(new MediaFileUpdatedEvent(
            trip.getTripId(),
            trip.getTripTitle(),
            trip.getTripKey(),
            trip.getUser().getUserId(),
            actorId,
            actorNickname,
            isOwner,
            updatedMediaFiles.size()
    ));
    return updatedMediaFiles.size();
  }

  @Transactional
  public int deleteMultipleMediaFiles(User user, String tripKey, MediaBatchDeleteRequest request) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);
    Long actorId = user.getUserId();
    String actorNickname = user.getUserNickName();
    boolean isOwner = trip.isOwner(user);

    List<MediaFile> mediaFiles = mediaFileRepository.findAllById(request.mediaFileIds());
    // 다른 여행의 사진 id가 섞이면 아무것도 지우지 않고 ACCESS_DENIED. 없는 id는 지금처럼 건너뛴다.
    MediaFileRows.byIdInTrip(mediaFiles, trip);

    List<String> mediaKeys = mediaFiles.stream()
            .flatMap(mf -> {
              List<String> keys = new ArrayList<>();
              if (mf.getMediaKey() != null) {
                keys.add(mf.getMediaKey());
              }
              String webpKey = s3KeyResolver.extractKey(mf.getMediaLink());
              if (webpKey != null && !webpKey.equals(mf.getMediaKey())) {
                keys.add(webpKey);
              }
              if (mf.getThumbnailKey() != null) {
                keys.add(mf.getThumbnailKey());
              }
              return keys.stream();
            })
            .distinct()
            .toList();

    mediaFileRepository.deleteAll(mediaFiles);

    eventPublisher.publishEvent(new MediaFilesS3DeleteRequestedEvent(mediaKeys));

    eventPublisher.publishEvent(new MediaFileDeletedEvent(
            trip.getTripId(),
            trip.getTripTitle(),
            trip.getTripKey(),
            trip.getUser().getUserId(),
            actorId,
            actorNickname,
            isOwner,
            mediaFiles.size()
    ));

    return mediaFiles.size();
  }

  @Transactional
  public void updateImageLocation(User user,
                                  String tripKey,
                                  Long mediaFileId,
                                  MediaLocationEditRequest request) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);
    MediaFile mf = mediaFileRepository.findById(mediaFileId)
            .orElseThrow(() -> new CustomException(ResultCode.MEDIA_FILE_NOT_FOUND));
    MediaFileRows.byIdInTrip(List.of(mf), trip);

    PinPoint pinPoint = pinPointService.assignPinPointWithQuery(trip, request.latitude(), request.longitude());
    mf.updateLocation(request.latitude(), request.longitude(), pinPoint);

    eventPublisher.publishEvent(new MediaLocationCacheEvictRequestedEvent(trip.getTripId(), mediaFileId));

    Long actorId = user.getUserId();
    String actorNickname = user.getUserNickName();
    boolean isOwner = trip.isOwner(user);
    eventPublisher.publishEvent(new MediaFileLocationUpdatedEvent(
            trip.getTripId(),
            trip.getTripTitle(),
            trip.getTripKey(),
            trip.getUser().getUserId(),
            mediaFileId,
            actorId,
            actorNickname,
            isOwner));
  }

  /**
   * 멱등 처리 요청. 타임아웃 재시도로 같은 배치가 다시 와도 이미 등록된 행은 건드리지 않고 현재 상태만 돌려준다.
   * 미등록 행(tempKey 있음, status 없음)만 메타를 갱신하고 등록 이벤트를 낸다. 응답은 요청 순서이고, 중복 id는 처음 위치에 한 번만 싣는다.
   */
  @Transactional
  public MediaProcessingResponse requestProcessing(User user, String tripKey, MediaProcessingRequest request) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);

    Map<Long, MediaProcessingRequest.Item> requested = new LinkedHashMap<>();
    request.items().forEach(item -> requested.putIfAbsent(item.mediaFileId(), item));

    Map<Long, MediaFile> byId = lockInTrip(requested.keySet(), trip);
    List<PinPoint> existingPinPoints = pinPointService.findAllByTripId(trip.getTripId());

    List<MediaProcessingResponse.Item> items = requested.values().stream()
            .map(reqItem -> {
              MediaFile mf = byId.get(reqItem.mediaFileId());
              if (mf == null) {
                return notFoundItem(reqItem.mediaFileId());
              }
              if (mf.getTempKey() != null && mf.getProcessingStatus() == null) {
                register(mf, reqItem, trip, existingPinPoints);
              }
              return currentItem(mf);
            })
            .toList();

    return new MediaProcessingResponse(items);
  }

  /**
   * FAILED 행만 다시 처리 대기(UPLOADED)로 돌리고 등록 이벤트를 다시 낸다. 그 밖의 행은 건드리지 않고 현재 상태를 돌려준다.
   * 원본 확인(HEAD)은 건당 네트워크 호출이라 행 잠금을 잡기 전에 끝낸다.
   */
  @Transactional
  public MediaProcessingResponse reprocess(User user, String tripKey, MediaReprocessRequest request) {
    Trip trip = tripAccessGuard.validateAccessibleTripByKey(tripKey, user);
    List<Long> ids = request.mediaFileIds().stream().distinct().toList();

    Map<String, Boolean> sourceExists = new HashMap<>();
    mediaFileRepository.findFailedTempKeys(trip.getTripId(), ids)
            .forEach(key -> sourceExists.put(key, s3UploadService.exists(key)));

    Map<Long, MediaFile> byId = lockInTrip(ids, trip);

    List<MediaProcessingResponse.Item> items = ids.stream()
            .map(id -> {
              MediaFile mf = byId.get(id);
              return mf == null ? notFoundItem(id) : reprocessRow(mf, sourceExists);
            })
            .toList();

    return new MediaProcessingResponse(items);
  }

  private MediaProcessingResponse.Item reprocessRow(MediaFile mf, Map<String, Boolean> sourceExists) {
    // FAILED가 아니면 멱등하게 현재 값을, v1·시드 행이면 LEGACY를 돌려준다.
    if (mf.getProcessingStatus() != ProcessingStatus.FAILED || mf.getTempKey() == null) {
      return currentItem(mf);
    }
    // HEAD를 모은 뒤 잠금 전에 FAILED가 된 행은 여기서 확인한다.
    if (!sourceExists.computeIfAbsent(mf.getTempKey(), s3UploadService::exists)) {
      return v2Item(mf, MediaProcessingResponse.SOURCE_MISSING_STATUS);
    }

    mf.restartProcessing();
    publishRegistered(mf);
    return currentItem(mf);
  }

  /**
   * 행 잠금(id 오름차순)으로 읽는다. 나중에 온 요청은 먼저 온 요청의 커밋을 기다린 뒤 바뀐 상태를 본다.
   */
  private Map<Long, MediaFile> lockInTrip(Collection<Long> ids, Trip trip) {
    return MediaFileRows.byIdInTrip(mediaFileRepository.findAllByIdForUpdate(ids), trip);
  }

  private void register(MediaFile mf, MediaProcessingRequest.Item reqItem, Trip trip,
                        List<PinPoint> existingPinPoints) {
    // EXIF가 없거나 깨진 사진도 배치 전체를 500으로 만들지 않는다. 앱의 기본값과 같은 "날짜 없음"·"위치 없음"으로 둔다.
    LocalDateTime recordDate = parseRecordDateOrUnknown(reqItem.recordDate());
    double latitude = reqItem.latitude() != null ? reqItem.latitude() : 0.0;
    double longitude = reqItem.longitude() != null ? reqItem.longitude() : 0.0;
    PinPoint pinPoint = pinPointService.assignPinPoint(existingPinPoints, trip, latitude, longitude);
    mf.updateRecordDate(recordDate);
    mf.updateLocation(latitude, longitude, pinPoint);
    mf.updateMediaLink(s3KeyResolver.buildUrl(mf.getTempKey()));
    mf.markUploaded();
    publishRegistered(mf);
  }

  private static LocalDateTime parseRecordDateOrUnknown(String value) {
    if (value == null || value.isBlank()) {
      return MediaFile.UNKNOWN_RECORD_DATE;
    }
    try {
      return DateFormatter.convertToLocalDateTime(value);
    } catch (DateTimeParseException e) {
      log.warn("[media] 처리 요청의 recordDate 형식 오류 — 날짜 없음으로 저장. length: {}", value.length());
      return MediaFile.UNKNOWN_RECORD_DATE;
    }
  }

  /** 워커 enqueue는 ImageProcessingPublisher가 커밋 뒤(AFTER_COMMIT)에 한다. 롤백되면 나가지 않는다. */
  private void publishRegistered(MediaFile mf) {
    eventPublisher.publishEvent(
            MediaFileRegisteredEvent.v2(mf.getMediaFileId(), mf.getTempKey(), mf.getFinalKey()));
  }

  private MediaProcessingResponse.Item notFoundItem(Long mediaFileId) {
    return new MediaProcessingResponse.Item(mediaFileId, null, null, MediaProcessingResponse.NOT_FOUND_STATUS);
  }

  /** 행의 현재 상태를 응답 항목으로 옮긴다. v1·시드 행(tempKey 없음)은 LEGACY이고 두 URL 모두 mediaLink다. */
  private MediaProcessingResponse.Item currentItem(MediaFile mf) {
    if (mf.getTempKey() == null) {
      return new MediaProcessingResponse.Item(
              mf.getMediaFileId(), mf.getMediaLink(), mf.getMediaLink(), UploadStatusResponse.LEGACY_STATUS);
    }
    ProcessingStatus status = mf.getProcessingStatus();
    return v2Item(mf, status == null ? null : status.name());
  }

  /** v2 행의 URL 규칙. PROCESSED는 임시 원본에 기대지 않도록 currentUrl도 변환본 URL이다. */
  private MediaProcessingResponse.Item v2Item(MediaFile mf, String status) {
    String finalUrl = s3KeyResolver.buildUrl(mf.getFinalKey());
    String currentUrl = mf.getProcessingStatus() == ProcessingStatus.PROCESSED
            ? finalUrl
            : s3KeyResolver.buildUrl(mf.getTempKey());
    return new MediaProcessingResponse.Item(mf.getMediaFileId(), currentUrl, finalUrl, status);
  }

}