package com.triptyche.backend.global.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class RedisStreamMaintenanceScheduler {

  private static final String IMAGE_PROCESSING_STREAM_KEY = "image-processing-stream";
  private static final long IMAGE_PROCESSING_MAX_LEN = 1000L;
  // 근사 트림이라 정확히 이 수에서 잘리지 않는다. pending 메시지가 재시도 전에 잘려 나가지 않을 만큼 넉넉히 둔다.
  private static final long MEDIA_PROCESSED_MAX_LEN = 10_000L;

  private final RedisTemplate<String, Object> redisTemplate;

  @Scheduled(fixedRate = 3_600_000)
  public void trimImageProcessingStream() {
    try {
      redisTemplate.opsForStream().trim(IMAGE_PROCESSING_STREAM_KEY, IMAGE_PROCESSING_MAX_LEN, true);
    } catch (Exception e) {
      log.warn("Redis Stream XTRIM 실패 - stream: {}", IMAGE_PROCESSING_STREAM_KEY, e);
    }
  }

  @Scheduled(fixedRate = 3_600_000)
  public void trimMediaProcessedStream() {
    try {
      redisTemplate.opsForStream().trim(MediaProcessedStreamConsumer.STREAM_KEY, MEDIA_PROCESSED_MAX_LEN, true);
    } catch (Exception e) {
      log.warn("Redis Stream XTRIM 실패 - stream: {}", MediaProcessedStreamConsumer.STREAM_KEY, e);
    }
  }
}