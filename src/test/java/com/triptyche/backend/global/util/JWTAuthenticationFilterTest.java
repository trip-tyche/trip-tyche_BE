package com.triptyche.backend.global.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@ExtendWith(MockitoExtension.class)
class JWTAuthenticationFilterTest {

  private static final String COUNTER = "ws.handshake.query_token";
  private static final String EMAIL = "user@example.com";

  @Mock
  private JwtTokenProvider jwtTokenProvider;

  private SimpleMeterRegistry meterRegistry;
  private JWTAuthenticationFilter filter;

  @BeforeEach
  void setUp() {
    SecurityContextHolder.clearContext();
    meterRegistry = new SimpleMeterRegistry();
    filter = new JWTAuthenticationFilter(jwtTokenProvider, meterRegistry);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  private MockHttpServletRequest requestWithQueryToken(String path, String token) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
    request.setParameter("token", token);
    return request;
  }

  private void givenValidToken(String token) {
    given(jwtTokenProvider.getAuthentication(token)).willReturn(
            new UsernamePasswordAuthenticationToken(EMAIL, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
  }

  private double queryTokenCount() {
    return meterRegistry.counter(COUNTER).count();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/ws", "/ws/", "/ws/info"})
  @DisplayName("/ws 경로의 ?token= 은 인증에 쓰이고 카운터가 오른다")
  void doFilter_givenQueryTokenOnWsPath_authenticatesAndCounts(String path) throws Exception {
    // given
    givenValidToken("valid-token");
    MockHttpServletRequest request = requestWithQueryToken(path, "valid-token");

    // when
    filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

    // then
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo(EMAIL);
    assertThat(queryTokenCount()).isEqualTo(1.0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/v1/trips", "/v1/trips/ws", "/ws-test.html", "/wsx", "/"})
  @DisplayName("/ws가 아닌 경로의 ?token= 은 무시된다 — 인증되지 않고 카운터도 오르지 않는다")
  void doFilter_givenQueryTokenOnOtherPath_ignored(String path) throws Exception {
    // given
    MockHttpServletRequest request = requestWithQueryToken(path, "valid-token");
    MockFilterChain chain = new MockFilterChain();

    // when
    filter.doFilter(request, new MockHttpServletResponse(), chain);

    // then
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(chain.getRequest()).isNotNull();
    assertThat(queryTokenCount()).isZero();
    verify(jwtTokenProvider, never()).getAuthentication(anyString());
  }

  @Test
  @DisplayName("컨텍스트 경로가 있으면 그것을 뺀 경로로 /ws를 판단한다")
  void doFilter_givenContextPath_matchesPathWithinApplication() throws Exception {
    // given
    givenValidToken("valid-token");
    MockHttpServletRequest wsRequest = requestWithQueryToken("/api/ws", "valid-token");
    wsRequest.setContextPath("/api");
    MockHttpServletRequest apiRequest = requestWithQueryToken("/api/v1/trips", "valid-token");
    apiRequest.setContextPath("/api");

    // when
    filter.doFilter(apiRequest, new MockHttpServletResponse(), new MockFilterChain());

    // then — /api/v1/trips 는 무시된다
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    assertThat(queryTokenCount()).isZero();

    // when
    filter.doFilter(wsRequest, new MockHttpServletResponse(), new MockFilterChain());

    // then — /api/ws 는 /ws로 인식된다
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    assertThat(queryTokenCount()).isEqualTo(1.0);
  }

  @Test
  @DisplayName("쿼리 토큰을 쓸 때마다 카운터가 오른다")
  void doFilter_givenRepeatedQueryTokens_countsEach() throws Exception {
    // given
    givenValidToken("valid-token");

    // when
    filter.doFilter(requestWithQueryToken("/ws", "valid-token"), new MockHttpServletResponse(), new MockFilterChain());
    filter.doFilter(requestWithQueryToken("/ws", "valid-token"), new MockHttpServletResponse(), new MockFilterChain());

    // then
    assertThat(queryTokenCount()).isEqualTo(2.0);
  }

  @Test
  @DisplayName("/ws에서 Authorization 헤더로 인증하면 쿼리 토큰 카운터는 오르지 않는다")
  void doFilter_givenBearerHeaderOnWsPath_doesNotCount() throws Exception {
    // given
    givenValidToken("header-token");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ws");
    request.addHeader("Authorization", "Bearer header-token");

    // when
    filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

    // then
    assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    assertThat(queryTokenCount()).isZero();
  }

  @Test
  @DisplayName("다른 경로에서도 Authorization 헤더 인증은 그대로 동작한다")
  void doFilter_givenBearerHeaderOnApiPath_authenticates() throws Exception {
    // given
    givenValidToken("header-token");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/trips");
    request.addHeader("Authorization", "Bearer header-token");

    // when
    filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

    // then
    assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo(EMAIL);
  }

  @Test
  @DisplayName("/ws의 만료된 쿼리 토큰은 401로 응답하고 체인을 중단한다")
  void doFilter_givenExpiredQueryTokenOnWsPath_returnsUnauthorized() throws Exception {
    // given
    willThrow(new CustomException(ResultCode.EXPIRED_JWT)).given(jwtTokenProvider).getAuthentication("expired-token");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    // when
    filter.doFilter(requestWithQueryToken("/ws", "expired-token"), response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(chain.getRequest()).isNull();
  }
}
