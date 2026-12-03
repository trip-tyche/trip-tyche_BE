package com.triptyche.backend.global.util;

import tools.jackson.databind.json.JsonMapper;
import com.triptyche.backend.global.common.RestResponse;
import com.triptyche.backend.global.exception.CustomException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

@Slf4j
public class JWTAuthenticationFilter extends OncePerRequestFilter {

  // 빈으로 등록되지 않는 필터라 스프링 매퍼를 주입받지 않는다. 다른 에러 응답과 형식을 맞추려고 Jackson 2 기본값으로 만든다.
  private static final JsonMapper ERROR_WRITER = JsonMapper.builder().configureForJackson2().build();

  private static final String WS_PATH = "/ws";

  private final JwtTokenProvider jwtTokenProvider;
  private final Counter queryTokenCounter;

  public JWTAuthenticationFilter(JwtTokenProvider jwtTokenProvider, MeterRegistry meterRegistry) {
    this.jwtTokenProvider = jwtTokenProvider;
    this.queryTokenCounter = Counter.builder("ws.handshake.query_token")
            .description("WebSocket 핸드셰이크에서 쿼리 파라미터(?token=)로 인증한 횟수")
            .register(meterRegistry);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
          throws ServletException, IOException {
    log.debug("JWTAuthenticationFilter 실행: URI = {}", request.getRequestURI());

    try {
      // Authorization 헤더 → 쿠키 → 쿼리 파라미터(/ws 한정) 순으로 토큰 추출
      String token = getTokenFromHeader(request);
      if (!StringUtils.hasText(token)) {
        token = getTokenFromCookies(request);
      }
      if (!StringUtils.hasText(token)) {
        token = getTokenFromQueryParam(request);
      }
      if (StringUtils.hasText(token)) {
        // 토큰 검증 시 만료되거나 유효하지 않으면 CustomException이 발생합니다.
        UsernamePasswordAuthenticationToken authentication = jwtTokenProvider.getAuthentication(token);
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);
      }
    } catch (CustomException ex) {
      response.setStatus(ex.getResultCode().getHttpStatus().value());
      response.setContentType("application/json;charset=UTF-8");
      String errorResponse = ERROR_WRITER.writeValueAsString(RestResponse.error(ex.getResultCode()));
      response.getWriter().write(errorResponse);
      return; // 필터 체인을 중단하여 이후 요청 처리하지 않음
    }
    filterChain.doFilter(request, response);
  }

  private static final String BEARER_PREFIX = "Bearer ";

  private String getTokenFromHeader(HttpServletRequest request) {
    String bearerToken = request.getHeader("Authorization");
    if (StringUtils.hasText(bearerToken) && bearerToken.startsWith(BEARER_PREFIX)) {
      return bearerToken.substring(BEARER_PREFIX.length());
    }
    return null;
  }

  private String getTokenFromCookies(HttpServletRequest request) {
    if (request.getCookies() != null) {
      for (Cookie cookie : request.getCookies()) {
        if ("access_token".equals(cookie.getName())) {
          return cookie.getValue();
        }
      }
    }
    return null;
  }

  // Deprecated: 쿼리 토큰은 URL(접근 로그·프록시 로그)에 남는 구 앱 호환용이라 /ws에서만 받는다.
  // 새 앱은 STOMP CONNECT 헤더(StompConnectAuthInterceptor)로 인증한다.
  // 제거 조건: ws.handshake.query_token 카운터가 0에 가깝고,
  // app.min-supported-version이 CONNECT 헤더를 쓰는 앱 버전 이상이 된 뒤.
  private String getTokenFromQueryParam(HttpServletRequest request) {
    if (!isWebSocketPath(request)) {
      return null;
    }
    String token = request.getParameter("token");
    if (StringUtils.hasText(token)) {
      queryTokenCounter.increment();
    }
    return token;
  }

  // 컨텍스트 경로를 뺀 요청 경로 기준이다. 이 앱은 컨텍스트 경로를 따로 두지 않아 요청 경로와 같다.
  private boolean isWebSocketPath(HttpServletRequest request) {
    String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    return path.equals(WS_PATH) || path.startsWith(WS_PATH + "/");
  }
}
