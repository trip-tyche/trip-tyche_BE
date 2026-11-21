package com.triptyche.backend.global.redis;

import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.DLQ_KEY;
import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.GROUP;
import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.STREAM_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.triptyche.backend.domain.media.service.MediaProcessingService;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.Outcome;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StreamOperations;

@ExtendWith(MockitoExtension.class)
class MediaProcessedStreamConsumerTest {

  @Mock
  private MediaProcessingService mediaProcessingService;
  @Mock
  private RedisTemplate<String, Object> redisTemplate;
  @Mock
  private StreamOperations<String, Object, Object> streamOperations;
  @Captor
  private ArgumentCaptor<MapRecord<String, String, String>> dlqCaptor;

  @InjectMocks
  private MediaProcessedStreamConsumer consumer;

  private static final RecordId RECORD_ID = RecordId.of("1700000000000-0");

  @BeforeEach
  void setUp() {
    lenient().doReturn(streamOperations).when(redisTemplate).opsForStream();
  }

  private static MapRecord<String, String, String> record(Map<String, String> fields) {
    return MapRecord.create(STREAM_KEY, fields).withId(RECORD_ID);
  }

  private void verifyAcked() {
    verify(streamOperations).acknowledge(eq(STREAM_KEY), eq(GROUP), eq(RECORD_ID));
  }

  private void verifyNotAcked() {
    verify(streamOperations, never()).acknowledge(any(), any(), any(RecordId[].class));
  }

  private void verifyNoDlq() {
    verify(streamOperations, never()).add(any(MapRecord.class));
  }

  private MapRecord<String, String, String> capturedDlqRecord() {
    verify(streamOperations).add(dlqCaptor.capture());
    return dlqCaptor.getValue();
  }

  @Nested
  @DisplayName("성공 메시지 처리")
  class SuccessMessage {

    @Test
    @DisplayName("UTC offset 포함 ISO-8601 processedAt을 LocalDateTime으로 정규화하여 applyProcessedResult를 호출하고 ACK한다")
    void onMessage_givenSuccessPayloadWithUtcOffset_callsApplyProcessedResultAndAcks() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "1",
          "finalKey", "processed/42/abc.webp",
          "processedAt", "2026-05-27T14:32:52.160586+00:00"
      )));

      verify(mediaProcessingService).applyProcessedResult(
          eq(1L),
          eq("processed/42/abc.webp"),
          isNull(),
          eq(LocalDateTime.of(2026, 5, 27, 14, 32, 52, 160_586_000))
      );
      verify(mediaProcessingService, never()).applyFailedResult(any(), any());
      verifyAcked();
      verifyNoDlq();
    }

    @Test
    @DisplayName("thumbKey가 있으면 함께 넘긴다")
    void onMessage_givenThumbKey_passesIt() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "1",
          "finalKey", "processed/42/abc.webp",
          "thumbKey", "processed/42/abc_thumb.webp",
          "processedAt", "2026-05-27T14:32:52+00:00"
      )));

      verify(mediaProcessingService).applyProcessedResult(
          eq(1L),
          eq("processed/42/abc.webp"),
          eq("processed/42/abc_thumb.webp"),
          eq(LocalDateTime.of(2026, 5, 27, 14, 32, 52))
      );
    }

    @Test
    @DisplayName("XACK가 실패해도 예외가 onMessage 밖으로 새지 않는다")
    void onMessage_givenAckFails_doesNotPropagateException() {
      doThrow(new RuntimeException("Redis 연결 끊김"))
          .when(streamOperations).acknowledge(any(), any(), any(RecordId[].class));

      consumer.onMessage(record(Map.of(
          "mediaFileId", "1",
          "finalKey", "processed/42/abc.webp",
          "processedAt", "2026-05-27T14:32:52+00:00"
      )));

      verifyAcked();
    }
  }

  @Nested
  @DisplayName("실패 메시지 처리")
  class FailureMessage {

    @Test
    @DisplayName("status=FAILED 필드를 포함한 메시지는 applyFailedResult를 호출하고 ACK한다")
    void onMessage_givenFailedPayload_callsApplyFailedResultAndAcks() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "2",
          "status", "FAILED",
          "reason", "처리 타임아웃"
      )));

      verify(mediaProcessingService).applyFailedResult(eq(2L), eq("처리 타임아웃"));
      verify(mediaProcessingService, never()).applyProcessedResult(any(), any(), any(), any());
      verifyAcked();
    }

    @Test
    @DisplayName("reason 필드 없는 실패 메시지는 'unknown'으로 fallback한다")
    void onMessage_givenFailedPayloadWithoutReason_usesUnknownFallback() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "3",
          "status", "FAILED"
      )));

      verify(mediaProcessingService).applyFailedResult(eq(3L), eq("unknown"));
    }
  }

  @Nested
  @DisplayName("잘못된 페이로드 처리")
  class InvalidPayload {

    @Test
    @DisplayName("스트림 생성용 init 항목은 DLQ 없이 조용히 ACK한다")
    void handle_givenInitMarker_acksWithoutDlq() {
      assertThat(consumer.handle(record(Map.of("init", "true")))).isEqualTo(Outcome.DONE);

      verifyAcked();
      verifyNoDlq();
    }

    @Test
    @DisplayName("mediaFileId가 없는 메시지는 서비스를 호출하지 않고 DLQ로 옮긴 뒤 ACK한다")
    void onMessage_givenMissingMediaFileId_movesToDlqAndAcks() {
      consumer.onMessage(record(Map.of(
          "finalKey", "processed/42/abc.webp",
          "processedAt", "2024-06-01T12:00:00+00:00"
      )));

      verify(mediaProcessingService, never()).applyProcessedResult(any(), any(), any(), any());
      verify(mediaProcessingService, never()).applyFailedResult(any(), any());
      MapRecord<String, String, String> dlq = capturedDlqRecord();
      assertThat(dlq.getStream()).isEqualTo(DLQ_KEY);
      assertThat(dlq.getValue())
          .containsEntry("finalKey", "processed/42/abc.webp")
          .containsEntry("original_id", RECORD_ID.getValue())
          .containsKey("failed_reason");
      verifyAcked();
    }

    @Test
    @DisplayName("mediaFileId가 숫자가 아닌 메시지는 DLQ로 옮긴 뒤 ACK한다")
    void onMessage_givenNonNumericMediaFileId_movesToDlqAndAcks() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "not-a-number",
          "finalKey", "processed/42/abc.webp",
          "processedAt", "2024-06-01T12:00:00+00:00"
      )));

      verify(mediaProcessingService, never()).applyProcessedResult(any(), any(), any(), any());
      assertThat(capturedDlqRecord().getValue()).containsEntry("mediaFileId", "not-a-number");
      verifyAcked();
    }

    @Test
    @DisplayName("processedAt이 잘못된 형식이면 서비스를 호출하지 않고 DLQ로 옮긴 뒤 ACK한다")
    void onMessage_givenMalformedProcessedAt_movesToDlqAndAcks() {
      consumer.onMessage(record(Map.of(
          "mediaFileId", "7",
          "finalKey", "processed/42/abc.webp",
          "processedAt", "not-a-timestamp"
      )));

      verify(mediaProcessingService, never()).applyProcessedResult(any(), any(), any(), any());
      verify(mediaProcessingService, never()).applyFailedResult(any(), any());
      assertThat(capturedDlqRecord().getValue()).containsEntry("mediaFileId", "7");
      verifyAcked();
    }

    @Test
    @DisplayName("DLQ 적재가 실패하면 ACK하지 않고 pending으로 남긴다")
    void onMessage_givenDlqAddFails_doesNotAck() {
      doThrow(new RuntimeException("Redis 연결 끊김"))
          .when(streamOperations).add(any(MapRecord.class));

      assertThat(consumer.handle(record(Map.of("mediaFileId", "not-a-number")))).isEqualTo(Outcome.RETRY_LATER);

      verifyNotAcked();
    }
  }

  @Nested
  @DisplayName("처리 중 예외")
  class ProcessingException {

    private final Map<String, String> payload = Map.of(
        "mediaFileId", "99",
        "finalKey", "processed/42/abc.webp",
        "processedAt", "2026-05-27T14:32:52.160586+00:00"
    );

    @Test
    @DisplayName("일시적 예외(DB 오류 등)는 ACK하지 않고 DLQ로도 보내지 않는다 — 재시도 대상")
    void onMessage_givenTransientFailure_leavesPending() {
      doThrow(new RuntimeException("DB 오류"))
          .when(mediaProcessingService).applyProcessedResult(any(), any(), any(), any());

      assertThat(consumer.handle(record(payload))).isEqualTo(Outcome.RETRY_LATER);

      verifyNotAcked();
      verifyNoDlq();
    }

    @Test
    @DisplayName("MEDIA_FILE_NOT_FOUND는 DLQ 없이 ACK한다")
    void onMessage_givenMediaFileNotFound_acksWithoutDlq() {
      doThrow(new CustomException(ResultCode.MEDIA_FILE_NOT_FOUND))
          .when(mediaProcessingService).applyProcessedResult(any(), any(), any(), any());

      assertThat(consumer.handle(record(payload))).isEqualTo(Outcome.DONE);

      verifyAcked();
      verifyNoDlq();
    }

    @Test
    @DisplayName("INVALID_MEDIA_STATE는 DLQ로 옮긴 뒤 ACK한다")
    void onMessage_givenInvalidMediaState_movesToDlqAndAcks() {
      doThrow(new CustomException(ResultCode.INVALID_MEDIA_STATE))
          .when(mediaProcessingService).applyFailedResult(any(), any());

      assertThat(consumer.handle(record(Map.of("mediaFileId", "5", "status", "FAILED"))))
          .isEqualTo(Outcome.DEAD_LETTERED);

      assertThat(capturedDlqRecord().getValue())
          .containsEntry("mediaFileId", "5")
          .containsEntry("original_id", RECORD_ID.getValue());
      verifyAcked();
    }
  }
}
