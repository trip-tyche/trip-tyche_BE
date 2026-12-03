package com.triptyche.backend.domain.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import com.triptyche.backend.domain.media.dto.MediaProcessingRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingResponse;
import com.triptyche.backend.domain.media.dto.MediaReprocessRequest;
import com.triptyche.backend.domain.media.event.MediaFileRegisteredEvent;
import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.media.model.ProcessingStatus;
import com.triptyche.backend.domain.media.repository.MediaFileRepository;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.model.TripStatus;
import com.triptyche.backend.domain.trip.repository.PinPointRepository;
import com.triptyche.backend.domain.trip.repository.TripRepository;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.repository.UserRepository;
import com.triptyche.backend.global.redis.ImageProcessingPublisher;
import com.triptyche.backend.global.redis.UnlocatedMediaHashRepository;
import com.triptyche.backend.global.s3.S3KeyResolver;
import com.triptyche.backend.global.s3.S3UploadService;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 처리 요청·재처리 동시성 테스트. 두 트랜잭션을 실제로 겹쳐야 하므로 클래스에 @Transactional을 붙이지 않고 데이터를 직접 지운다.
 *
 * <p>먼저 온 요청(A)이 행 잠금을 잡은 채 커밋 전에 멈추고, 그동안 같은 id로 두 번째 요청(B)을 보낸다.
 * 잠금이 없다면 B는 A가 바꾸기 전 상태를 읽고 한 번 더 등록한다(잠금 조회를 findAllById로 바꾸면 이벤트 2회로 실패한다).
 * 잠금이 있으면 B는 A의 커밋까지 기다린 뒤 바뀐 상태(UPLOADED)를 보고 현재 값만 돌려준다.
 */
@SpringBootTest
@ActiveProfiles("local")
class MediaProcessingConcurrencyIntegrationTest {

  private static final long HOLD_MILLIS = 300;

  @Autowired
  private MediaCommandService mediaCommandService;
  @Autowired
  private MediaFileRepository mediaFileRepository;
  @Autowired
  private PinPointRepository pinPointRepository;
  @Autowired
  private TripRepository tripRepository;
  @Autowired
  private UserRepository userRepository;
  @Autowired
  private CommittedRegisteredEvents committedEvents;

  @MockitoBean
  private S3KeyResolver s3KeyResolver;
  @MockitoBean
  private S3UploadService s3UploadService;
  // 실제 Redis 스트림에 XADD하지 않도록 막는다. 발행 횟수는 CommittedRegisteredEvents로 센다.
  @MockitoBean
  private ImageProcessingPublisher imageProcessingPublisher;
  @MockitoBean
  private UnlocatedMediaHashRepository unlocatedMediaHashRepository;
  @MockitoBean
  private UnlocatedMediaCacheService unlocatedMediaCacheService;
  @MockitoBean
  private RedisTemplate<String, String> redisTemplate;
  @MockitoBean
  private SimpMessagingTemplate simpMessagingTemplate;

  private User owner;
  private Trip trip;

  @TestConfiguration
  static class Config {
    @Bean
    CommittedRegisteredEvents committedRegisteredEvents() {
      return new CommittedRegisteredEvents();
    }
  }

  /** 커밋까지 간 등록 이벤트만 모은다. ImageProcessingPublisher와 같은 AFTER_COMMIT 단계다. */
  static class CommittedRegisteredEvents {
    final List<MediaFileRegisteredEvent> events = new CopyOnWriteArrayList<>();

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void on(MediaFileRegisteredEvent event) {
      events.add(event);
    }
  }

  @BeforeEach
  void setUp() {
    committedEvents.events.clear();
    owner = userRepository.save(User.builder()
        .userName("동시성유저").userNickName("concurrency-nick")
        .userEmail("concurrency@test.com").provider("kakao").build());
    trip = tripRepository.save(Trip.builder()
        .user(owner).tripTitle("동시성 여행").country("한국")
        .startDate(LocalDate.of(2024, 1, 1)).endDate(LocalDate.of(2024, 1, 3))
        .hashtags("test").status(TripStatus.CONFIRMED).build());
  }

  @AfterEach
  void tearDown() {
    mediaFileRepository.deleteAll(mediaFileRepository.findByTripTripId(trip.getTripId()));
    pinPointRepository.deleteAll(pinPointRepository.findAllByTripTripId(trip.getTripId()));
    tripRepository.deleteById(trip.getTripId());
    userRepository.deleteById(owner.getUserId());
  }

  @Test
  @DisplayName("처리 요청: 같은 id를 두 스레드가 동시에 요청 → 나중 요청은 잠금에서 기다리고, 이벤트 1회, 둘 다 예외 없음")
  void requestProcessing_concurrentSameId_publishesOnce() throws Exception {
    MediaFile mf = saveV2Row(null);
    MediaProcessingRequest request = new MediaProcessingRequest(List.of(
        new MediaProcessingRequest.Item(mf.getMediaFileId(), "2024-01-01T12:00:00", 37.5, 127.0)));

    List<MediaProcessingResponse> responses = runWhileFirstHoldsLock(
        () -> mediaCommandService.requestProcessing(owner, trip.getTripKey(), request));

    assertPublishedOnceAndSameResponse(mf, responses);
  }

  @Test
  @DisplayName("재처리: 같은 FAILED id를 두 스레드가 동시에 요청 → 나중 요청은 잠금 뒤 UPLOADED를 보고, 이벤트 1회")
  void reprocess_concurrentSameId_publishesOnce() throws Exception {
    MediaFile mf = saveV2Row(ProcessingStatus.FAILED);
    given(s3UploadService.exists(mf.getTempKey())).willReturn(true);
    MediaReprocessRequest request = new MediaReprocessRequest(List.of(mf.getMediaFileId()));

    List<MediaProcessingResponse> responses = runWhileFirstHoldsLock(
        () -> mediaCommandService.reprocess(owner, trip.getTripKey(), request));

    assertPublishedOnceAndSameResponse(mf, responses);
    assertThat(mediaFileRepository.findById(mf.getMediaFileId()).orElseThrow().getFailureReason()).isNull();
  }

  private MediaFile saveV2Row(ProcessingStatus status) {
    return mediaFileRepository.save(MediaFile.builder()
        .trip(trip)
        .mediaType("image/webp")
        .mediaKey("processed/" + trip.getTripId() + "/same.webp")
        .tempKey("temp/" + trip.getTripId() + "/same.jpg")
        .finalKey("processed/" + trip.getTripId() + "/same.webp")
        .processingStatus(status)
        .failureReason(status == ProcessingStatus.FAILED ? "max retry exceeded" : null)
        .build());
  }

  /**
   * 첫 buildUrl 호출에서 A를 붙잡는다. 두 서비스 모두 행 잠금 뒤에만 buildUrl을 부르므로 이때 A는 잠금을 쥐고 커밋 전이다.
   * B를 보낸 뒤 B가 DB 잠금 대기로 멈춰 있는지 확인하고 A를 놓아 준다.
   */
  private List<MediaProcessingResponse> runWhileFirstHoldsLock(Callable<MediaProcessingResponse> call)
      throws Exception {
    CountDownLatch firstHoldsLock = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    AtomicBoolean first = new AtomicBoolean(true);
    given(s3KeyResolver.buildUrl(anyString())).willAnswer(inv -> {
      if (first.compareAndSet(true, false)) {
        firstHoldsLock.countDown();
        releaseFirst.await(5, TimeUnit.SECONDS);
      }
      return "https://mock-url.com/" + inv.getArgument(0);
    });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    AtomicReference<Thread> threadB = new AtomicReference<>();
    try {
      Future<MediaProcessingResponse> a = executor.submit(call);
      assertThat(firstHoldsLock.await(5, TimeUnit.SECONDS)).isTrue();

      Future<MediaProcessingResponse> b = executor.submit(() -> {
        threadB.set(Thread.currentThread());
        return call.call();
      });

      // A가 잠금을 쥐고 있는 동안 B는 끝나지 못하고 DB 잠금 대기 상태여야 한다.
      // 고정 sleep 한 번으로 보면 느린 머신에서 B가 아직 잠금에 닿지 않아(RUNNABLE) 깨질 수 있어, 대기 상태가 될 때까지 기다린다.
      assertThat(awaitBlocked(threadB, b)).isTrue();
      TimeUnit.MILLISECONDS.sleep(HOLD_MILLIS);
      assertThat(b.isDone()).isFalse();
      assertThat(committedEvents.events).isEmpty();

      releaseFirst.countDown();
      return List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
    } finally {
      releaseFirst.countDown();
      executor.shutdownNow();
    }
  }

  private boolean awaitBlocked(AtomicReference<Thread> thread, Future<?> future) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline && !future.isDone()) {
      Thread t = thread.get();
      if (t != null && (t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING)) {
        return true;
      }
      TimeUnit.MILLISECONDS.sleep(10);
    }
    return false;
  }

  private void assertPublishedOnceAndSameResponse(MediaFile mf, List<MediaProcessingResponse> responses) {
    MediaProcessingResponse responseA = responses.get(0);
    MediaProcessingResponse responseB = responses.get(1);
    assertThat(responseA.items()).singleElement()
        .extracting(MediaProcessingResponse.Item::status).isEqualTo("UPLOADED");
    assertThat(responseB).isEqualTo(responseA);
    assertThat(committedEvents.events)
        .singleElement()
        .extracting(MediaFileRegisteredEvent::mediaFileId)
        .isEqualTo(mf.getMediaFileId());
    assertThat(mediaFileRepository.findById(mf.getMediaFileId()).orElseThrow().getProcessingStatus())
        .isEqualTo(ProcessingStatus.UPLOADED);
  }
}
