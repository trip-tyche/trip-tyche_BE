package com.triptyche.backend.global.redis;

import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.GROUP;
import static com.triptyche.backend.global.redis.MediaProcessedStreamConsumer.STREAM_KEY;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 처리하다 실패해 ACK되지 않은 media-processed-stream 메시지를 다시 처리한다.
 * 우리 컨슈머가 가진 pending 중 5분 넘게 멈춘 것을 XCLAIM으로 다시 가져와 리스너와 같은 경로로 넘긴다.
 * 이미 4번 전달됐으면(최초 1회 + 재시도 3회) 더 시도하지 않고 DLQ로 보낸다.
 *
 * <p>다른 컨슈머 이름이 가진 pending은 건드리지 않는다. 고정 이름 도입 전 배포마다 바뀐 이름으로 쌓인
 * 과거 pending은 운영자가 데이터 복구 뒤 직접 정리한다.
 */
@Slf4j
@Component
public class MediaProcessedRetryScheduler {

  static final Duration MIN_IDLE = Duration.ofMinutes(5);
  static final int MAX_DELIVERIES = 3;
  static final int BATCH_SIZE = 100;

  private final RedisTemplate<String, Object> redisTemplate;
  private final MediaProcessedStreamConsumer consumer;
  private final String consumerName;

  public MediaProcessedRetryScheduler(
      RedisTemplate<String, Object> redisTemplate,
      MediaProcessedStreamConsumer consumer,
      @Value("${triptyche.media.processed-stream.consumer-name:api}") String consumerName
  ) {
    this.redisTemplate = redisTemplate;
    this.consumer = consumer;
    this.consumerName = consumerName;
  }

  @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
  public void retryPending() {
    try {
      PendingMessages pending = redisTemplate.opsForStream()
          .pending(STREAM_KEY, Consumer.from(GROUP, consumerName), Range.unbounded(), BATCH_SIZE);

      RecordId[] idleIds = pending.stream()
          .filter(p -> p.getElapsedTimeSinceLastDelivery().compareTo(MIN_IDLE) >= 0)
          .map(PendingMessage::getId)
          .toArray(RecordId[]::new);
      if (idleIds.length == 0) {
        return;
      }

      Map<RecordId, Long> deliveryCounts = pending.stream()
          .collect(Collectors.toMap(PendingMessage::getId, PendingMessage::getTotalDeliveryCount));

      // XCLAIM은 전달 횟수를 1 올리고, 그새 다른 곳에서 처리돼 idle이 줄어든 메시지는 돌려주지 않는다.
      List<MapRecord<String, String, String>> claimed = redisTemplate.<String, String>opsForStream()
          .claim(STREAM_KEY, GROUP, consumerName, MIN_IDLE, idleIds);

      for (MapRecord<String, String, String> message : claimed) {
        long deliveries = deliveryCounts.getOrDefault(message.getId(), 0L);
        if (deliveries > MAX_DELIVERIES) {
          consumer.moveToDlq(message, "최대 재시도 초과 (" + deliveries + "회 전달)");
        } else {
          consumer.handle(message);
        }
      }
    } catch (Exception e) {
      log.warn("[media-processed-stream] pending 재시도 실패", e);
    }
  }
}
