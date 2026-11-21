package com.triptyche.backend.global.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import com.triptyche.backend.global.util.JwtTokenProvider;
import java.security.Principal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

@ExtendWith(MockitoExtension.class)
class StompConnectAuthInterceptorTest {

  private static final String EMAIL = "user@example.com";

  @Mock
  private JwtTokenProvider jwtTokenProvider;

  @InjectMocks
  private StompConnectAuthInterceptor interceptor;

  // 운영 경로(StompDecoder)처럼 accessor를 mutable로 둬야 인터셉터가 setUser를 호출할 수 있다.
  private Message<?> buildMessage(StompCommand command, String authorization, Principal principal) {
    StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
    accessor.setLeaveMutable(true);
    if (authorization != null) {
      accessor.addNativeHeader("Authorization", authorization);
    }
    accessor.setUser(principal);
    accessor.setSessionId("test-session");
    return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
  }

  private Principal userOf(Message<?> message) {
    return MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class).getUser();
  }

  private Principal principalOf(String name) {
    return () -> name;
  }

  @Nested
  @DisplayName("CONNECT + Authorization: Bearer 헤더")
  class ConnectWithBearer {

    @Test
    @DisplayName("유효한 토큰이면 user가 설정되고 name이 이메일이다")
    void connect_givenValidToken_setsUser() {
      // given
      given(jwtTokenProvider.getAuthentication("valid-token")).willReturn(
              new UsernamePasswordAuthenticationToken(EMAIL, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
      Message<?> message = buildMessage(StompCommand.CONNECT, "Bearer valid-token", null);

      // when
      Message<?> result = interceptor.preSend(message, null);

      // then
      assertThat(userOf(result)).isNotNull();
      assertThat(userOf(result).getName()).isEqualTo(EMAIL);
      assertThat(((UsernamePasswordAuthenticationToken) userOf(result)).getAuthorities())
              .extracting("authority").containsExactly("ROLE_USER");
    }

    @Test
    @DisplayName("핸드셰이크 principal이 이미 있어도 CONNECT 헤더의 토큰이 우선한다")
    void connect_givenValidToken_overridesHandshakePrincipal() {
      // given
      given(jwtTokenProvider.getAuthentication("valid-token")).willReturn(
              new UsernamePasswordAuthenticationToken(EMAIL, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
      Message<?> message = buildMessage(StompCommand.CONNECT, "Bearer valid-token", principalOf("stale@example.com"));

      // when
      Message<?> result = interceptor.preSend(message, null);

      // then
      assertThat(userOf(result).getName()).isEqualTo(EMAIL);
    }

    @Test
    @DisplayName("만료된 토큰이면 MessageDeliveryException을 던진다")
    void connect_givenExpiredToken_throwsException() {
      // given
      willThrow(new CustomException(ResultCode.EXPIRED_JWT)).given(jwtTokenProvider).getAuthentication("expired-token");
      Message<?> message = buildMessage(StompCommand.CONNECT, "Bearer expired-token", null);

      // when & then
      assertThatThrownBy(() -> interceptor.preSend(message, null))
              .isInstanceOf(MessageDeliveryException.class)
              .hasMessage("invalid token");
    }

    @Test
    @DisplayName("변조된 토큰이면 MessageDeliveryException을 던진다")
    void connect_givenTamperedToken_throwsException() {
      // given
      willThrow(new CustomException(ResultCode.INVALID_JWT)).given(jwtTokenProvider).getAuthentication("tampered-token");
      Message<?> message = buildMessage(StompCommand.CONNECT, "Bearer tampered-token", principalOf(EMAIL));

      // when & then — 핸드셰이크 principal이 있어도 잘못된 토큰을 보냈다면 연결을 거부한다
      assertThatThrownBy(() -> interceptor.preSend(message, null))
              .isInstanceOf(MessageDeliveryException.class)
              .hasMessage("invalid token");
    }

    @Test
    @DisplayName("Bearer 형식이 아닌 헤더면 토큰 검증 없이 MessageDeliveryException을 던진다")
    void connect_givenNonBearerHeader_throwsException() {
      // given
      Message<?> message = buildMessage(StompCommand.CONNECT, "Basic abc", null);

      // when & then
      assertThatThrownBy(() -> interceptor.preSend(message, null))
              .isInstanceOf(MessageDeliveryException.class)
              .hasMessage("invalid token");
      verify(jwtTokenProvider, never()).getAuthentication(anyString());
    }
  }

  @Nested
  @DisplayName("인증을 건드리지 않고 통과하는 경우")
  class PassThrough {

    @Test
    @DisplayName("CONNECT인데 Authorization 헤더가 없으면 기존 principal을 유지한 채 통과한다")
    void connect_givenNoAuthorizationHeader_keepsPrincipal() {
      // given
      Message<?> message = buildMessage(StompCommand.CONNECT, null, principalOf(EMAIL));

      // when
      Message<?> result = interceptor.preSend(message, null);

      // then
      assertThat(result).isSameAs(message);
      assertThat(userOf(result).getName()).isEqualTo(EMAIL);
      verify(jwtTokenProvider, never()).getAuthentication(anyString());
    }

    @Test
    @DisplayName("CONNECT가 아닌 프레임은 Authorization 헤더가 있어도 검증 없이 통과한다")
    void send_givenAuthorizationHeader_passesUntouched() {
      // given
      Message<?> message = buildMessage(StompCommand.SEND, "Bearer ignored-token", principalOf(EMAIL));

      // when
      Message<?> result = interceptor.preSend(message, null);

      // then
      assertThat(result).isSameAs(message);
      assertThat(userOf(result).getName()).isEqualTo(EMAIL);
      verify(jwtTokenProvider, never()).getAuthentication(anyString());
    }

    @Test
    @DisplayName("SUBSCRIBE 프레임도 검증 없이 통과한다")
    void subscribe_passesUntouched() {
      // given
      Message<?> message = buildMessage(StompCommand.SUBSCRIBE, null, principalOf(EMAIL));

      // when
      Message<?> result = interceptor.preSend(message, null);

      // then
      assertThat(result).isSameAs(message);
      verify(jwtTokenProvider, never()).getAuthentication(anyString());
    }
  }
}
