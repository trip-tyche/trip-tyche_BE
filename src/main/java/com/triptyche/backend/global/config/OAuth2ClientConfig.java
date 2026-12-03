package com.triptyche.backend.global.config;

import java.util.List;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientProperties;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientPropertiesMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistration.ClientSettings;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;

/**
 * Spring Security 7부터 authorization_code 등록은 PKCE(code_challenge)를 기본으로 붙인다(requireProofKey=true).
 * 카카오는 REST API의 PKCE를 공식 문서에 명시하지 않으므로, Boot 3 시절과 같은 요청을 보내도록 끈다.
 * 등록 정보 자체는 Boot가 application.yml로 만드는 것과 같다. PKCE를 켜려면 이 클래스를 지우면 된다.
 */
@Configuration
public class OAuth2ClientConfig {

  @Bean
  public InMemoryClientRegistrationRepository clientRegistrationRepository(OAuth2ClientProperties properties) {
    ClientSettings withoutPkce = ClientSettings.builder().requireProofKey(false).build();

    List<ClientRegistration> registrations = new OAuth2ClientPropertiesMapper(properties)
            .asClientRegistrations()
            .values()
            .stream()
            .map(registration -> ClientRegistration.withClientRegistration(registration)
                    .clientSettings(withoutPkce)
                    .build())
            .toList();

    return new InMemoryClientRegistrationRepository(registrations);
  }
}
