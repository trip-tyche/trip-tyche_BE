package com.triptyche.backend.global.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triptyche.backend.global.websocket.StompConnectAuthInterceptor;
import com.triptyche.backend.global.websocket.StompTopicAuthInterceptor;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.converter.DefaultContentTypeResolver;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

  private final ObjectMapper objectMapper;
  private final StompConnectAuthInterceptor stompConnectAuthInterceptor;
  private final StompTopicAuthInterceptor stompTopicAuthInterceptor;
  private final CorsProperties corsProperties;

  @Override
  public void configureMessageBroker(MessageBrokerRegistry config) {
    config.enableSimpleBroker("/topic")
            .setHeartbeatValue(new long[]{25000, 25000})
            .setTaskScheduler(heartBeatScheduler());
    config.setApplicationDestinationPrefixes("/app");
  }

  @Bean
  public TaskScheduler heartBeatScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1); // heartbeat용이라 작게 설정
    scheduler.setThreadNamePrefix("wss-heartbeat-");
    scheduler.initialize();
    return scheduler;
  }

  @Override
  public void registerStompEndpoints(StompEndpointRegistry registry) {
    registry.addEndpoint("/ws")
            .setAllowedOrigins(corsProperties.toArray());
  }

  @Override
  public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
    registration.setSendTimeLimit(15 * 1000)        // 메시지 전송 시간 제한 (15초)
                .setSendBufferSizeLimit(512 * 1024) // 전송 버퍼 크기 제한 (512KB)
                .setMessageSizeLimit(64 * 1024);    // 단일 메시지 크기 제한 (64KB)
  }

  @Override
  public void configureClientInboundChannel(ChannelRegistration registration) {
    // CONNECT에서 principal을 먼저 정해야 뒤의 SUBSCRIBE 가드가 그 principal로 검사한다.
    registration.interceptors(stompConnectAuthInterceptor, stompTopicAuthInterceptor);
  }

  @Override
  public boolean configureMessageConverters(List<MessageConverter> messageConverters) {
    DefaultContentTypeResolver resolver = new DefaultContentTypeResolver();
    resolver.setDefaultMimeType(MimeTypeUtils.APPLICATION_JSON);

    MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
    converter.setObjectMapper(objectMapper);
    converter.setContentTypeResolver(resolver);

    messageConverters.add(converter);
    return false;
  }
}