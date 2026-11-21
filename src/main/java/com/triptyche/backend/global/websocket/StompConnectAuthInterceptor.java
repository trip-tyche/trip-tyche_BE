package com.triptyche.backend.global.websocket;

import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.util.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * STOMP CONNECT 프레임의 {@code Authorization: Bearer <token>} 헤더로 세션 principal을 정한다.
 * 토큰이 URL에 남지 않고, 재연결마다 최신 토큰을 보낼 수 있다.
 * 헤더가 없으면 핸드셰이크 principal(웹 쿠키·구 앱 쿼리 토큰)을 그대로 쓴다.
 * {@link StompTopicAuthInterceptor}보다 먼저 실행돼야 한다.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StompConnectAuthInterceptor implements ChannelInterceptor {

  private static final String BEARER_PREFIX = "Bearer ";

  private final JwtTokenProvider jwtTokenProvider;

  @Override
  public Message<?> preSend(Message<?> message, MessageChannel channel) {
    // wrap()은 복사본을 돌려줘 setUser가 메시지에 반영되지 않는다. 원본 accessor를 써야 한다.
    StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);

    if (accessor == null || accessor.getCommand() != StompCommand.CONNECT) {
      return message;
    }

    String authorization = accessor.getFirstNativeHeader(HttpHeaders.AUTHORIZATION);
    if (!StringUtils.hasText(authorization)) {
      return message;
    }

    accessor.setUser(authenticate(authorization));
    return message;
  }

  private Authentication authenticate(String authorization) {
    if (!authorization.startsWith(BEARER_PREFIX)) {
      log.warn("STOMP CONNECT 거부 — Bearer 형식이 아닌 Authorization 헤더");
      throw new MessageDeliveryException("invalid token");
    }
    try {
      return jwtTokenProvider.getAuthentication(authorization.substring(BEARER_PREFIX.length()));
    } catch (CustomException e) {
      log.warn("STOMP CONNECT 거부 — 유효하지 않은 토큰: resultCode={}", e.getResultCode());
      throw new MessageDeliveryException("invalid token");
    }
  }
}
