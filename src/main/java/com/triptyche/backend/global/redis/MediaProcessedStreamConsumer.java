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
 *
 * <p>스트림·그룹·컨슈머 이름은 이 클래스의 상수가 유일한 출처다. 그룹 생성·구독({@code RedisConfig}),
 * 재시도({@link MediaProcessedRetryScheduler}), trim이 모두 이 상수를 쓴다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MediaProcessedStreamConsumer implements StreamListener<String, MapRecord<String, String, String>> {

  public static final String STREAM_KEY = "media-processed-stream";
  public static final String GROUP = "media-processed-workers";
  public static final String DLQ_KEY = "media-processed-dlq";
  /**
   * 배포마다 바뀌는 호스트명(컨테이너 id)을 쓰면 이전 이름이 가진 pending을 아무도 재시도하지 않는다.
   * API 인스턴스가 하나라 고정값으로 충분하다. 인스턴스를 늘리면 인스턴스마다 다른 고정 이름이 필요하다.
   */
  public static final String CONSUMER_NAME = "api";
  /** 스트림이 없을 때 그룹을 만들려고 RedisConfig가 넣는 자리표시 항목의 필드. 결과 메시지가 아니다. */
  public static final String INIT_FIELD = "init";

  /** 메시지 하나를 다룬 결과. 재시도 스케줄러가 배치를 계속할지 판단하는 데 쓴다. */
  enum Outcome {
    /** 처리 끝(성공·이미 반영·미디어 삭제됨). ACK했다. */
    DONE,
    /** 재시도해도 소용없어 DLQ로 옮기고 ACK했다. */
    DEAD_LETTERED,
    /** 일시 오류로 ACK하지 않았다. pending으로 남아 다음 재시도를 기다린다. */
    RETRY_LATER
  }

  private final MediaProcessingService mediaProcessingService;
  private final RedisTemplate<String, Object> redisTemplate;

  @Override
  public void onMessage(MapRecord<String, String, String> message) {
    handle(message);
  }

  /** 리스너와 재시도 스케줄러가 함께 쓰는 처리 경로. */
  Outcome handle(MapRecord<String, String, String> message) {
    Map<String, String> fields = message.getValue();
    if (fields.containsKey(INIT_FIELD) && !fields.containsKey("mediaFileId")) {
      acknowledge(message);
      return Outcome.DONE;
    }
    boolean failed = "FAILED".equals(fields.get("status"));

    Long mediaFileId;
    LocalDateTime processedAt = null;
    try {
      mediaFileId = Long.parseLong(fields.get("mediaFileId"));
      if (!failed) {
        processedAt = OffsetDateTime.parse(fields.get("processedAt")).toLocalDateTime();
      }
    } catch (RuntimeException e) {
      return moveToDlq(message, "페이로드 파싱 실패: " + e.getClass().getSimpleName() + " " + e.getMessage());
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
      return Outcome.DONE;
    } catch (CustomException e) {
      if (e.getResultCode() == ResultCode.MEDIA_FILE_NOT_FOUND) {
        log.warn("[media-processed-stream] 미디어가 이미 삭제됨 — ACK 처리. mediaFileId: {}, id: {}",
            mediaFileId, message.getId());
        acknowledge(message);
        return Outcome.DONE;
      }
      if (e.getResultCode() == ResultCode.INVALID_MEDIA_STATE) {
        return moveToDlq(message, "상태 전이 불가: " + e.getMessage());
      }
      return leavePending(message, mediaFileId, e);
    } catch (Exception e) {
      return leavePending(message, mediaFileId, e);
    }
  }

  /** 원본 필드에 failed_reason·original_id를 붙여 DLQ에 넣고 ACK한다. 워커의 image-processing-dlq와 같은 형식. */
  Outcome moveToDlq(MapRecord<String, String, String> message, String reason) {
    Map<String, String> dlqFields = new LinkedHashMap<>(message.getValue());
    dlqFields.put("failed_reason", reason);
    dlqFields.put("original_id", message.getId().getValue());
    try {
      redisTemplate.opsForStream().add(MapRecord.create(DLQ_KEY, dlqFields));
    } catch (Exception e) {
      // DLQ에 못 넣었으면 ACK도 하지 않는다. pending으로 남겨 다음 재시도에서 다시 옮긴다.
      log.warn("[media-processed-stream] DLQ 이동 실패 — pending 유지. id: {}, reason: {}", message.getId(), reason, e);
      return Outcome.RETRY_LATER;
    }
    log.error("[media-processed-stream] DLQ 이동 — id: {}, reason: {}, fields: {}",
        message.getId(), reason, message.getValue());
    // XADD 뒤 XACK가 실패하면 다음 재시도에서 DLQ에 한 번 더 들어갈 수 있다. 드물고 무해해서 그대로 둔다.
    acknowledge(message);
    return Outcome.DEAD_LETTERED;
  }

  private void acknowledge(MapRecord<String, String, String> message) {
    try {
      redisTemplate.opsForStream().acknowledge(STREAM_KEY, GROUP, message.getId());
    } catch (Exception e) {
      // 처리는 끝났다. pending으로 남아도 재시도 때 멱등하게 다시 ACK된다.
      log.warn("[media-processed-stream] XACK 실패 — id: {}", message.getId(), e);
    }
  }

  private Outcome leavePending(MapRecord<String, String, String> message, Long mediaFileId, Exception e) {
    // 장애 중에는 메시지마다 실패하므로 error로 남기면 Sentry가 넘친다. 최종 실패는 DLQ 이동 때 error로 남긴다.
    log.warn("[media-processed-stream] 처리 실패 — 재시도 대기. mediaFileId: {}, id: {}, errorType: {}, errorMsg: {}",
        mediaFileId, message.getId(), e.getClass().getSimpleName(), e.getMessage(), e);
    return Outcome.RETRY_LATER;
  }
}
