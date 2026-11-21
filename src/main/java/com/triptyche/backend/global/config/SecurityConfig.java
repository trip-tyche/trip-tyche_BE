package com.triptyche.backend.global.config;

import com.triptyche.backend.global.exception.CustomAccessDeniedHandler;
import com.triptyche.backend.global.exception.CustomAuthenticationEntryPoint;
import com.triptyche.backend.global.oauth.AppOAuth2AuthorizationRequestResolver;
import com.triptyche.backend.global.oauth.CustomOAuth2AuthenticationFailureHandler;
import com.triptyche.backend.global.oauth.OAuth2LoginSuccessHandler;
import com.triptyche.backend.global.oauth.service.OAuth2Service;
import com.triptyche.backend.global.util.JWTAuthenticationFilter;
import com.triptyche.backend.global.util.JwtTokenProvider;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

  private final OAuth2Service oAuth2Service;
  private final OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;
  private final CustomOAuth2AuthenticationFailureHandler customOAuth2AuthenticationFailureHandler;
  private final CustomAuthenticationEntryPoint customAuthenticationEntryPoint;
  private final CustomAccessDeniedHandler customAccessDeniedHandler;
  private final CorsProperties corsProperties;
  private final AppOAuth2AuthorizationRequestResolver appOAuth2AuthorizationRequestResolver;

  @Bean
  @Order(2)
  public SecurityFilterChain securityFilterChain(HttpSecurity http, JwtTokenProvider jwtTokenProvider,
                                                 MeterRegistry meterRegistry) throws Exception {
    http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers(
                            "/swagger-ui/**",
                            "/v3/api-docs/**",
                            "/swagger-resources/**",
                            "/webjars/**",
                            "/oauth2/**",
                            "/login/**",
                            "/signin/oauth2/code/**",
                            "/signin/oauth2/authorization/**",
                            "/upload/**",
                            "/oauth2/success",
                            "/oauth2/authorization/**",
                            "/actuator/health",
                            "/actuator/health/**",
                            "/actuator/info",
                            "/actuator/prometheus",
                            "/v1/auth/refresh",
                            "/v1/auth/logout",
                            "/v1/auth/test-token",
                            "/v1/auth/guest",
                            "/v1/app/config",
                            "/ws/**",
                            "/ws-test.html",  // WebSocket 로컬 테스트 페이지
                            // sendError 후의 /error 재요청이 인증 실패로 처리돼 원래 상태코드가 401로 덮이지 않게 한다.
                            "/error"
                    )
                    .permitAll()
                    .requestMatchers(HttpMethod.GET,   "/v1/users/*/notifications", "/v1/notifications/**").hasAnyRole("USER", "GUEST")
                    .requestMatchers(HttpMethod.PATCH, "/v1/shares/**", "/v1/notifications/**").hasAnyRole("USER", "GUEST")
                    .requestMatchers(HttpMethod.POST,   "/v1/**").hasRole("USER")
                    .requestMatchers(HttpMethod.PUT,    "/v1/**").hasRole("USER")
                    .requestMatchers(HttpMethod.DELETE, "/v1/**").hasRole("USER")
                    .requestMatchers(HttpMethod.PATCH,  "/v1/**").hasRole("USER")
                    .requestMatchers("/v1/**").authenticated()
                    .anyRequest().authenticated()
            )
            .oauth2Login(oauth2 -> oauth2
                    .userInfoEndpoint(userInfo -> userInfo
                            .userService(oAuth2Service)
                    )
                    .successHandler(oAuth2LoginSuccessHandler)
                    .failureHandler(customOAuth2AuthenticationFailureHandler)
                    .authorizationEndpoint(authorization -> authorization
                            .baseUri("/oauth2/authorization")   // 인증 시작 경로
                            .authorizationRequestResolver(appOAuth2AuthorizationRequestResolver))
                    .redirectionEndpoint(redirection -> redirection
                            .baseUri("/signin/oauth2/code/*"))  // 인증 콜백 경로
            )
            .exceptionHandling(exceptionHandling ->
                    exceptionHandling
                            .authenticationEntryPoint(customAuthenticationEntryPoint)
                            .accessDeniedHandler(customAccessDeniedHandler))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .addFilterBefore(new JWTAuthenticationFilter(jwtTokenProvider, meterRegistry), UsernamePasswordAuthenticationFilter.class);

    return http.build();
  }

  @Bean
  public CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration configuration = new CorsConfiguration();
    configuration.setAllowedOrigins(corsProperties.allowedOrigins());
    configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
    configuration.setAllowedHeaders(List.of("*"));
    configuration.setAllowCredentials(true);

    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", configuration);
    source.registerCorsConfiguration("/ws/**", configuration); // WebSocket 경로 허용
    return source;
  }

}

