package com.triptyche.backend.global.redis;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.ErrorHandler;

/**
 * Redis Stream 폴링 실패 처리.
 *
 * <ul>
 *   <li>종료 중: 컨테이너 stop()은 진행 중인 XREADGROUP(pollTimeout)을 기다리지 않는다. 직후 커넥션 팩토리가 닫히면
 *       그 읽기가 "Connection closed"로 실패하는데, 이를 ERROR로 남기면 배포마다 Sentry 이벤트가 생긴다. debug로 낮춘다.</li>
 *   <li>실행 중: 구독은 취소하지 않으므로(cancelOnError=false) 폴링 루프가 곧바로 다시 읽는다. Redis 장애 중
 *       빈 루프로 CPU와 로그를 태우지 않도록 실패마다 잠깐 쉬고, ERROR는 일정 간격으로 한 번만 남긴다.</li>
 * </ul>
 */
@Slf4j
public class StreamPollErrorHandler implements ErrorHandler {

  static final Duration BACKOFF = Duration.ofSeconds(1);
  static final Duration ERROR_LOG_INTERVAL = Duration.ofMinutes(5);

  private final BooleanSupplier containerRunning;
  private final Duration backoff;
  private final LongSupplier clockMillis;
  private long lastErrorLoggedAt = Long.MIN_VALUE;

  public StreamPollErrorHandler(BooleanSupplier containerRunning) {
    this(containerRunning, BACKOFF, System::currentTimeMillis);
  }

  StreamPollErrorHandler(BooleanSupplier containerRunning, Duration backoff, LongSupplier clockMillis) {
    this.containerRunning = containerRunning;
    this.backoff = backoff;
    this.clockMillis = clockMillis;
  }

  @Override
  public void handleError(Throwable t) {
    if (!containerRunning.getAsBoolean()) {
      log.debug("종료 중 Redis Stream 폴링 중단: {}", t.getMessage());
      return;
    }

    logThrottled(t);
    pause();
  }

  // 폴링 스레드 하나만 호출하지만, 리스너 실패도 같은 핸들러로 오므로 동기화해 둔다.
  private synchronized void logThrottled(Throwable t) {
    long now = clockMillis.getAsLong();
    if (lastErrorLoggedAt == Long.MIN_VALUE || now - lastErrorLoggedAt >= ERROR_LOG_INTERVAL.toMillis()) {
      lastErrorLoggedAt = now;
      log.error("Redis Stream 폴링 실패 — {}초마다 다시 시도하며, 같은 실패는 {}분 동안 debug로만 남긴다",
          backoff.toSeconds(), ERROR_LOG_INTERVAL.toMinutes(), t);
      return;
    }
    log.debug("Redis Stream 폴링 실패(반복): {}", t.getMessage());
  }

  private void pause() {
    if (backoff.isZero()) {
      return;
    }
    try {
      Thread.sleep(backoff.toMillis());
    } catch (InterruptedException e) {
      // 종료 신호다. 플래그를 살려 두면 폴링 루프가 구독을 정리하고 빠져나간다.
      Thread.currentThread().interrupt();
    }
  }
}
