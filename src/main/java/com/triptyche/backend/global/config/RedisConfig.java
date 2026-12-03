package com.triptyche.backend.global.config;

import com.triptyche.backend.global.redis.MediaProcessedStreamConsumer;
import com.triptyche.backend.global.redis.StreamPollErrorHandler;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.api.StatefulConnection;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.data.redis.health.DataRedisHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class RedisConfig {

  @Value("${spring.data.redis.host}")
  private String host;

  @Value("${spring.data.redis.port:6379}")
  private int port;

  @Value("${spring.data.redis.timeout:5000}")
  private int timeout;

  @Value("${spring.data.redis.password:}")
  private String password;

  @Bean
  public RedisConnectionFactory redisConnectionFactory() {

    RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration(host, port);

    if (password != null && !password.isEmpty()) {
      redisConfig.setPassword(password);
    }

    GenericObjectPoolConfig<StatefulConnection<?, ?>> poolConfig = new GenericObjectPoolConfig<>();
    poolConfig.setMaxTotal(8);         // 최대 연결 수
    poolConfig.setMaxIdle(8);          // 최대 유휴 연결 수
    poolConfig.setMinIdle(2);          // 최소 유휴 연결 수 (중요: 연결 유지를 위한 설정)
    poolConfig.setTestOnBorrow(true);  // 연결 가져올 때 테스트
    poolConfig.setTestOnReturn(true);  // 연결 반환 시 테스트
    poolConfig.setTestWhileIdle(true); // 유휴 상태 테스트

    SocketOptions socketOptions = SocketOptions.builder()
            .connectTimeout(Duration.ofMillis(timeout))
            .build();

    ClientOptions clientOptions = ClientOptions.builder()
            .socketOptions(socketOptions)
            .autoReconnect(true)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build();

    LettuceClientConfiguration clientConfig = LettucePoolingClientConfiguration.builder()
            .poolConfig(poolConfig)
            .clientOptions(clientOptions)
            .commandTimeout(Duration.ofMillis(timeout))
            .shutdownTimeout(Duration.ofSeconds(5))
            .build();

    LettuceConnectionFactory factory = new LettuceConnectionFactory(redisConfig, clientConfig);
    factory.afterPropertiesSet();
    return factory;
  }

  @Bean
  public RedisTemplate<String, Object> redisTemplate() {
    RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();
    redisTemplate.setConnectionFactory(redisConnectionFactory());

    redisTemplate.setKeySerializer(new StringRedisSerializer());
    redisTemplate.setHashKeySerializer(new StringRedisSerializer());

    redisTemplate.setValueSerializer(new StringRedisSerializer());
    redisTemplate.setHashValueSerializer(new StringRedisSerializer());

    redisTemplate.setEnableDefaultSerializer(false);
    redisTemplate.afterPropertiesSet();
    return redisTemplate;
  }

  @Bean
  public DataRedisHealthIndicator redisHealthIndicator(RedisConnectionFactory redisConnectionFactory) {
    return new DataRedisHealthIndicator(redisConnectionFactory);
  }

  @Bean
  public StreamMessageListenerContainer<String, MapRecord<String, String, String>> mediaProcessedStreamContainer(
      RedisConnectionFactory connectionFactory,
      MediaProcessedStreamConsumer consumer
  ) {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(4);
    executor.setQueueCapacity(16);
    executor.setThreadNamePrefix("media-processed-");
    executor.initialize();

    AtomicReference<StreamMessageListenerContainer<?, ?>> containerRef = new AtomicReference<>();

    StreamMessageListenerContainer.StreamMessageListenerContainerOptions<String, MapRecord<String, String, String>> options =
        StreamMessageListenerContainer.StreamMessageListenerContainerOptions.builder()
            .pollTimeout(Duration.ofSeconds(2))
            .serializer(new StringRedisSerializer())
            .executor(executor)
            .errorHandler(new StreamPollErrorHandler(() -> {
              StreamMessageListenerContainer<?, ?> c = containerRef.get();
              return c != null && c.isRunning();
            }))
            .build();

    StreamMessageListenerContainer<String, MapRecord<String, String, String>> container =
        StreamMessageListenerContainer.create(connectionFactory, options);
    containerRef.set(container);

    try {
      redisTemplate().opsForStream().createGroup(MediaProcessedStreamConsumer.STREAM_KEY, MediaProcessedStreamConsumer.GROUP);
    } catch (Exception createFailed) {
      // BUSYGROUP(그룹이 이미 있음)이 평소 기동이다. 그때는 아무것도 하지 않는다.
      // 그 밖의 실패는 스트림이 아직 없는 경우라, XADD로 먼저 만든 뒤 다시 시도한다.
      // 이 init 항목은 컨슈머가 조용히 ACK한다.
      if (!isBusyGroup(createFailed)) {
        try {
          redisTemplate().opsForStream().add(
              MapRecord.create(MediaProcessedStreamConsumer.STREAM_KEY, Map.of(MediaProcessedStreamConsumer.INIT_FIELD, "true")));
          redisTemplate().opsForStream().createGroup(MediaProcessedStreamConsumer.STREAM_KEY, MediaProcessedStreamConsumer.GROUP);
        } catch (Exception e) {
          // 재시도 실패 시에도 컨테이너는 기동 — 스트림이 추후 생성되면 자동 구독
        }
      }
    }

    return startListening(container, consumer);
  }

  private static boolean isBusyGroup(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t.getMessage() != null && t.getMessage().contains("BUSYGROUP")) {
        return true;
      }
    }
    return false;
  }

  private StreamMessageListenerContainer<String, MapRecord<String, String, String>> startListening(
      StreamMessageListenerContainer<String, MapRecord<String, String, String>> container,
      MediaProcessedStreamConsumer consumer
  ) {
    // receive()는 오류가 나면 구독을 영구히 취소한다(cancelOnError 기본값 true).
    // 그러면 Redis 재시작·네트워크 순단 한 번에 앱을 재시작할 때까지 결과를 아무도 읽지 않는다.
    // 한 번도 전달되지 않은 메시지는 pending에도 없어 재시도 스케줄러로도 살릴 수 없으므로, 구독을 유지한다.
    // 장애 중 즉시 재시도로 도는 것은 StreamPollErrorHandler가 쉬어 가며 막는다.
    container.register(
        StreamMessageListenerContainer.StreamReadRequest
            .builder(StreamOffset.create(MediaProcessedStreamConsumer.STREAM_KEY, ReadOffset.lastConsumed()))
            .consumer(Consumer.from(MediaProcessedStreamConsumer.GROUP, MediaProcessedStreamConsumer.CONSUMER_NAME))
            .autoAcknowledge(false)
            .cancelOnError(t -> false)
            .build(),
        consumer
    );

    container.start();
    return container;
  }
}
