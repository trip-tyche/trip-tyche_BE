package com.triptyche.backend.global.redis;

import com.triptyche.backend.domain.media.service.MediaProcessingService;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.stereotype.Component;

/**
 * 워커의 처리 결과를 반영한다. ACK는 메시지를 다 다룬 뒤에만 보낸다.
 * <ul>
 *   <li>성공(이미 PROCESSED라 건너뛴 경우 포함) → ACK</li>
 *   <li>미디어가 그새 삭제됨 → ACK (재시도해도 결과가 같다)</li>
 *   <li>페이로드가 깨졌거나 상태 전이가 불가능 → DLQ로 옮기고 ACK</li>
 *   <li>그 밖의 예외(DB 장애 등) → ACK하지 않는다. pending으로 남아 {@link MediaProcessedRetryScheduler}가 다시 시도한다.</li>
 * </ul>
 * 리스너에서 예외가 새면 컨테이너가 구독을 취소하므로 이 클래스는 예외를 밖으로 던지지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MediaProcessedStreamConsumer implements StreamListener<String, MapRecord<String, String, String>> {

  public static final String STREAM_KEY = "media-processed-stream";
  public static final String GROUP = "media-processed-workers";
  public static final String DLQ_KEY = "media-processed-dlq";

  private final MediaProcessingService mediaProcessingService;
  private final RedisTemplate<String, Object> redisTemplate;

  @Override
  public void onMessage(MapRecord<String, String, String> message) {
    handle(message);
  }

  /** 리스너와 재시도 스케줄러가 함께 쓰는 처리 경로. */
  public void handle(MapRecord<String, String, String> message) {
    Map<String, String> fields = message.getValue();
    boolean failed = "FAILED".equals(fields.get("status"));

    Long mediaFileId;
    LocalDateTime processedAt = null;
    try {
      mediaFileId = Long.parseLong(fields.get("mediaFileId"));
      if (!failed) {
        processedAt = OffsetDateTime.parse(fields.get("processedAt")).toLocalDateTime();
      }
    } catch (RuntimeException e) {
      moveToDlq(message, "페이로드 파싱 실패: " + e.getClass().getSimpleName() + " " + e.getMessage());
      return;
    }

    try {
      if (failed) {
        mediaProcessingService.applyFailedResult(mediaFileId, fields.getOrDefault("reason", "unknown"));
      } else {
        // 구버전 워커는 thumbKey를 보내지 않는다.
        mediaProcessingService.applyProcessedResult(
            mediaFileId, fields.get("finalKey"), fields.get("thumbKey"), processedAt);
      }
      acknowledge(message);
    } catch (CustomException e) {
      if (e.getResultCode() == ResultCode.MEDIA_FILE_NOT_FOUND) {
        log.warn("[media-processed-stream] 미디어가 이미 삭제됨 — ACK 처리. mediaFileId: {}, id: {}",
            mediaFileId, message.getId());
        acknowledge(message);
      } else if (e.getResultCode() == ResultCode.INVALID_MEDIA_STATE) {
        moveToDlq(message, "상태 전이 불가: " + e.getMessage());
      } else {
        leavePending(message, mediaFileId, e);
      }
    } catch (Exception e) {
      leavePending(message, mediaFileId, e);
    }
  }

  /** 원본 필드에 failed_reason·original_id를 붙여 DLQ에 넣고 ACK한다. 워커의 image-processing-dlq와 같은 형식. */
  public void moveToDlq(MapRecord<String, String, String> message, String reason) {
    Map<String, String> dlqFields = new LinkedHashMap<>(message.getValue());
    dlqFields.put("failed_reason", reason);
    dlqFields.put("original_id", message.getId().getValue());
    try {
      redisTemplate.opsForStream().add(MapRecord.create(DLQ_KEY, dlqFields));
    } catch (Exception e) {
      // DLQ에 못 넣었으면 ACK도 하지 않는다. pending으로 남겨 다음 재시도에서 다시 옮긴다.
      log.warn("[media-processed-stream] DLQ 이동 실패 — pending 유지. id: {}, reason: {}", message.getId(), reason, e);
      return;
    }
    log.error("[media-processed-stream] DLQ 이동 — id: {}, reason: {}, fields: {}",
        message.getId(), reason, message.getValue());
    acknowledge(message);
  }

  private void acknowledge(MapRecord<String, String, String> message) {
    try {
      redisTemplate.opsForStream().acknowledge(STREAM_KEY, GROUP, message.getId());
    } catch (Exception e) {
      // 처리는 끝났다. pending으로 남아도 재시도 때 멱등하게 다시 ACK된다.
      log.warn("[media-processed-stream] XACK 실패 — id: {}", message.getId(), e);
    }
  }

  private void leavePending(MapRecord<String, String, String> message, Long mediaFileId, Exception e) {
    // 장애 중에는 메시지마다 실패하므로 error로 남기면 Sentry가 넘친다. 최종 실패는 DLQ 이동 때 error로 남긴다.
    log.warn("[media-processed-stream] 처리 실패 — 재시도 대기. mediaFileId: {}, id: {}, errorType: {}, errorMsg: {}",
        mediaFileId, message.getId(), e.getClass().getSimpleName(), e.getMessage(), e);
  }
}
