package com.triptyche.backend.global.websocket;

import static org.assertj.core.api.Assertions.assertThat;

import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.repository.UserRepository;
import com.triptyche.backend.global.util.JwtSecretKeyManager;
import com.triptyche.backend.global.util.JwtTokenProvider;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.CompositeMessageConverter;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

/**
 * 실제 Tomcat에서 핸드셰이크 → STOMP CONNECT → SUBSCRIBE 전체 경로와 HTTP 쿼리 토큰 범위를 검증한다.
 * 단위 테스트로는 CONNECT에서 건 principal이 이후 SUBSCRIBE 가드까지 전달되는지 확인할 수 없다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class WebSocketAuthIntegrationTest {

  private static final long TIMEOUT_SECONDS = 5;
  private static final String QUERY_TOKEN_COUNTER = "ws.handshake.query_token";

  @LocalServerPort
  private int port;

  @Autowired
  private JwtTokenProvider jwtTokenProvider;

  @Autowired
  private JwtSecretKeyManager jwtSecretKeyManager;

  @Autowired
  private UserRepository userRepository;

  @Autowired
  private SimpMessagingTemplate messagingTemplate;

  @Autowired
  private MeterRegistry meterRegistry;

  private WebSocketStompClient stompClient;
  private StompSession session;
  private User user;
  private User otherUser;
  private String userToken;

  @BeforeEach
  void setUp() {
    stompClient = new WebSocketStompClient(new StandardWebSocketClient());
    // 서버는 JSON으로 발행하고 ERROR 프레임은 text/plain이라 둘 다 문자열로 받는다.
    stompClient.setMessageConverter(
            new CompositeMessageConverter(List.of(new StringMessageConverter(), new MappingJackson2MessageConverter())));
    user = saveUser();
    otherUser = saveUser();
    userToken = tokenOf(user);
  }

  @AfterEach
  void tearDown() {
    if (session != null && session.isConnected()) {
      session.disconnect();
    }
    stompClient.stop();
  }

  private User saveUser() {
    String email = "ws_" + UUID.randomUUID() + "@triptyche.com";
    return userRepository.save(User.builder().userName("ws-user").userEmail(email).provider("kakao").build());
  }

  private String tokenOf(User target) {
    return jwtTokenProvider.createAccessToken(target.getUserEmail(), List.of("ROLE_USER"), "kakao");
  }

  private String expiredTokenOf(User target) {
    Date past = new Date(System.currentTimeMillis() - 60_000);
    return Jwts.builder()
            .setSubject(target.getUserEmail())
            .claim("roles", List.of("ROLE_USER"))
            .claim("provider", "kakao")
            .setIssuedAt(new Date(past.getTime() - 60_000))
            .setExpiration(past)
            .signWith(jwtSecretKeyManager.getSecretKey("kakao"), SignatureAlgorithm.HS256)
            .compact();
  }

  private String tamperedTokenOf(User target) {
    String token = tokenOf(target);
    return token.substring(0, token.lastIndexOf('.') + 1) + "invalidsignature";
  }

  private double queryTokenCount() {
    return meterRegistry.counter(QUERY_TOKEN_COUNTER).count();
  }

  private StompHeaders connectHeaders(String bearerToken) {
    StompHeaders headers = new StompHeaders();
    if (bearerToken != null) {
      headers.add("Authorization", "Bearer " + bearerToken);
    }
    return headers;
  }

  /** 세션 단위로 연결 결과와 ERROR 프레임·연결 끊김을 기록한다. 구독 메시지는 구독마다 따로 받는다. */
  private static class Recorder extends StompSessionHandlerAdapter {

    CompletableFuture<StompSession> connected;
    final CompletableFuture<String> failure = new CompletableFuture<>();

    @Override
    public Type getPayloadType(StompHeaders headers) {
      return String.class;
    }

    @Override
    public void handleFrame(StompHeaders headers, Object payload) {
      failure.complete("ERROR frame: " + headers.getFirst("message"));
    }

    @Override
    public void handleTransportError(StompSession session, Throwable exception) {
      failure.complete("transport: " + exception.getMessage());
    }

    boolean isConnected() {
      return connected.isDone() && !connected.isCompletedExceptionally();
    }
  }

  private Recorder connect(String handshakeQuery, StompHeaders connectHeaders) {
    Recorder recorder = new Recorder();
    recorder.connected = stompClient.connectAsync(
            "ws://localhost:" + port + "/ws" + handshakeQuery, new WebSocketHttpHeaders(), connectHeaders, recorder);
    return recorder;
  }

  private StompSession awaitConnected(Recorder recorder) throws Exception {
    session = recorder.connected.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    return session;
  }

  private BlockingQueue<String> subscribe(StompSession stompSession, String topic) {
    BlockingQueue<String> messages = new LinkedBlockingQueue<>();
    stompSession.subscribe(topic, new StompFrameHandler() {
      @Override
      public Type getPayloadType(StompHeaders headers) {
        return String.class;
      }

      @Override
      public void handleFrame(StompHeaders headers, Object payload) {
        messages.add((String) payload);
      }
    });
    return messages;
  }

  /** SUBSCRIBE는 비동기라 구독이 등록될 때까지 반복 발행하며 메시지가 도착하는지 본다. */
  private boolean receivesBroadcast(BlockingQueue<String> messages, String topic) throws InterruptedException {
    for (int attempt = 0; attempt < 30; attempt++) {
      messagingTemplate.convertAndSend(topic, "ping");
      if (messages.poll(200, TimeUnit.MILLISECONDS) != null) {
        return true;
      }
    }
    return false;
  }

  private String mediaTopicOf(User target) {
    return "/topic/media-processed/" + target.getUserId();
  }

  @Test
  @DisplayName("핸드셰이크에 토큰이 없어도 CONNECT 헤더의 토큰으로 자기 토픽을 구독하고 메시지를 받는다")
  void connectHeader_givenValidToken_allowsOwnTopic() throws Exception {
    // given
    StompSession stompSession = awaitConnected(connect("", connectHeaders(userToken)));

    // when
    BlockingQueue<String> messages = subscribe(stompSession, mediaTopicOf(user));

    // then
    assertThat(receivesBroadcast(messages, mediaTopicOf(user))).isTrue();
  }

  @Test
  @DisplayName("CONNECT 헤더로 인증해도 다른 사용자의 토픽 구독은 ERROR로 거부된다")
  void connectHeader_givenValidToken_rejectsOtherUsersTopic() throws Exception {
    // given
    Recorder recorder = connect("", connectHeaders(userToken));
    StompSession stompSession = awaitConnected(recorder);

    // when
    subscribe(stompSession, mediaTopicOf(otherUser));

    // then
    assertThat(recorder.failure.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).startsWith("ERROR frame");
  }

  @Test
  @DisplayName("핸드셰이크 토큰도 CONNECT 헤더도 없으면 사용자 토픽 구독이 거부된다")
  void noCredentials_rejectsUserTopic() throws Exception {
    // given
    Recorder recorder = connect("", connectHeaders(null));
    StompSession stompSession = awaitConnected(recorder);

    // when
    subscribe(stompSession, mediaTopicOf(user));

    // then
    assertThat(recorder.failure.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).startsWith("ERROR frame");
  }

  @Test
  @DisplayName("CONNECT 헤더의 만료된 토큰은 연결 자체가 거부된다")
  void connectHeader_givenExpiredToken_rejectsConnection() throws Exception {
    // when
    Recorder recorder = connect("", connectHeaders(expiredTokenOf(user)));

    // then
    assertThat(recorder.failure.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).startsWith("ERROR frame");
    assertThat(recorder.isConnected()).isFalse();
  }

  @Test
  @DisplayName("CONNECT 헤더의 변조된 토큰은 연결 자체가 거부된다")
  void connectHeader_givenTamperedToken_rejectsConnection() throws Exception {
    // when
    Recorder recorder = connect("", connectHeaders(tamperedTokenOf(user)));

    // then
    assertThat(recorder.failure.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).startsWith("ERROR frame");
    assertThat(recorder.isConnected()).isFalse();
  }

  @Test
  @DisplayName("구 앱 호환: 핸드셰이크 ?token= 으로도 인증되고 카운터가 오른다")
  void handshakeQueryToken_stillAuthenticates_andCounts() throws Exception {
    // given
    double before = queryTokenCount();
    StompSession stompSession = awaitConnected(connect("?token=" + userToken, connectHeaders(null)));

    // when
    BlockingQueue<String> messages = subscribe(stompSession, mediaTopicOf(user));

    // then
    assertThat(receivesBroadcast(messages, mediaTopicOf(user))).isTrue();
    assertThat(queryTokenCount()).isEqualTo(before + 1);
  }

  @Test
  @DisplayName("CONNECT 헤더로 인증하면 쿼리 토큰 카운터는 오르지 않는다")
  void connectHeader_doesNotCountQueryToken() throws Exception {
    // given
    double before = queryTokenCount();
    Recorder recorder = connect("", connectHeaders(userToken));

    // when
    awaitConnected(recorder);

    // then
    assertThat(queryTokenCount()).isEqualTo(before);
  }

  @Test
  @DisplayName("/v1/** 의 ?token= 은 무시되어 401이고, Authorization 헤더는 그대로 인증된다")
  void httpQueryToken_onApiPath_isIgnored() throws Exception {
    // given
    HttpClient client = HttpClient.newHttpClient();
    URI withQuery = URI.create("http://localhost:" + port + "/v1/trips?token=" + userToken);
    URI withoutQuery = URI.create("http://localhost:" + port + "/v1/trips");

    // when
    HttpResponse<String> queryResponse = client.send(
            HttpRequest.newBuilder(withQuery).GET().build(), HttpResponse.BodyHandlers.ofString());
    HttpResponse<String> headerResponse = client.send(
            HttpRequest.newBuilder(withoutQuery).header("Authorization", "Bearer " + userToken).GET().build(),
            HttpResponse.BodyHandlers.ofString());

    // then
    assertThat(queryResponse.statusCode()).isEqualTo(401);
    assertThat(headerResponse.statusCode()).isNotIn(401, 403);
  }
}
