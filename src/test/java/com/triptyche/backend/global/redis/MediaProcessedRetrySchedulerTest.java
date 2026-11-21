package com.triptyche.backend.global.redis;

import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.CONSUMER_NAME;
import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.GROUP;
import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.STREAM_KEY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StreamOperations;

@ExtendWith(MockitoExtension.class)
class MediaProcessedRetrySchedulerTest {

  private static final Consumer CONSUMER = Consumer.from(GROUP, CONSUMER_NAME);

  @Mock
  private RedisTemplate<String, Object> redisTemplate;
  @Mock
  private StreamOperations<String, String, String> streamOperations;
  @Mock
  private MediaProcessedStreamConsumer consumer;

  private MediaProcessedRetryScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler = new MediaProcessedRetryScheduler(redisTemplate, consumer);
    doReturn(streamOperations).when(redisTemplate).opsForStream();
  }

  private static PendingMessage pending(String id, Duration idle, long deliveries) {
    return new PendingMessage(RecordId.of(id), CONSUMER, idle, deliveries);
  }

  private static MapRecord<String, String, String> record(String id) {
    return MapRecord.create(STREAM_KEY, Map.of("mediaFileId", "1")).withId(RecordId.of(id));
  }

  private void givenPending(PendingMessage... messages) {
    given(streamOperations.pending(eq(STREAM_KEY), eq(CONSUMER), eq(Range.unbounded()),
        eq((long) MediaProcessedRetryScheduler.BATCH_SIZE)))
        .willReturn(new PendingMessages(GROUP, List.of(messages)));
  }

  @Test
  @DisplayName("전달 횟수가 3회 이하인 pending은 claim 후 리스너와 같은 경로로 다시 처리한다")
  void retryPending_givenFewDeliveries_rehandles() {
    givenPending(pending("1-0", Duration.ofMinutes(10), 2));
    MapRecord<String, String, String> claimed = record("1-0");
    given(streamOperations.claim(eq(STREAM_KEY), eq(GROUP), eq(CONSUMER_NAME),
        eq(MediaProcessedRetryScheduler.MIN_IDLE), eq(RecordId.of("1-0"))))
        .willReturn(List.of(claimed));

    scheduler.retryPending();

    verify(consumer).handle(claimed);
    verify(consumer, never()).moveToDlq(any(), anyString());
  }

  @Test
  @DisplayName("전달 횟수가 3회를 넘은 pending은 다시 처리하지 않고 DLQ로 보낸다")
  void retryPending_givenTooManyDeliveries_movesToDlq() {
    givenPending(pending("2-0", Duration.ofMinutes(10), 4));
    MapRecord<String, String, String> claimed = record("2-0");
    given(streamOperations.claim(eq(STREAM_KEY), eq(GROUP), eq(CONSUMER_NAME),
        eq(MediaProcessedRetryScheduler.MIN_IDLE), eq(RecordId.of("2-0"))))
        .willReturn(List.of(claimed));

    scheduler.retryPending();

    verify(consumer).moveToDlq(eq(claimed), anyString());
    verify(consumer, never()).handle(any());
  }

  @Test
  @DisplayName("전달 횟수가 정확히 3회면 아직 DLQ로 보내지 않고 다시 처리한다(경계)")
  void retryPending_givenExactlyMaxDeliveries_rehandles() {
    givenPending(pending("4-0", Duration.ofMinutes(10), MediaProcessedRetryScheduler.MAX_DELIVERIES));
    MapRecord<String, String, String> claimed = record("4-0");
    given(streamOperations.claim(eq(STREAM_KEY), eq(GROUP), eq(CONSUMER_NAME),
        eq(MediaProcessedRetryScheduler.MIN_IDLE), eq(RecordId.of("4-0"))))
        .willReturn(List.of(claimed));

    scheduler.retryPending();

    verify(consumer).handle(claimed);
    verify(consumer, never()).moveToDlq(any(), anyString());
  }

  @Test
  @DisplayName("재처리 중 일시 오류가 나면 그 회차의 나머지는 처리하지 않는다")
  void retryPending_givenRetryLater_stopsBatch() {
    givenPending(pending("5-0", Duration.ofMinutes(10), 1), pending("6-0", Duration.ofMinutes(10), 1));
    MapRecord<String, String, String> first = record("5-0");
    MapRecord<String, String, String> second = record("6-0");
    given(streamOperations.claim(eq(STREAM_KEY), eq(GROUP), eq(CONSUMER_NAME),
        eq(MediaProcessedRetryScheduler.MIN_IDLE), eq(RecordId.of("5-0")), eq(RecordId.of("6-0"))))
        .willReturn(List.of(first, second));
    given(consumer.handle(first)).willReturn(MediaProcessedStreamConsumer.Outcome.RETRY_LATER);

    scheduler.retryPending();

    verify(consumer).handle(first);
    verify(consumer, never()).handle(second);
  }

  @Test
  @DisplayName("5분이 안 된 pending은 claim하지 않는다")
  void retryPending_givenRecentPending_skips() {
    givenPending(pending("3-0", Duration.ofMinutes(1), 1));

    scheduler.retryPending();

    verify(streamOperations, never()).claim(anyString(), anyString(), anyString(), any(Duration.class),
        any(RecordId[].class));
    verify(consumer, never()).handle(any());
  }

  @Test
  @DisplayName("Redis 오류가 나도 예외가 스케줄러 밖으로 새지 않는다")
  void retryPending_givenRedisError_doesNotThrow() {
    given(streamOperations.pending(anyString(), any(Consumer.class), any(), anyLong()))
        .willThrow(new RuntimeException("Redis 연결 끊김"));

    scheduler.retryPending();

    verify(consumer, never()).handle(any());
  }
}
