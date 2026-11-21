package com.triptyche.backend.domain.notification.service;

import com.triptyche.backend.domain.notification.dto.NotificationDetailResponse;
import com.triptyche.backend.domain.notification.dto.NotificationResponse;
import com.triptyche.backend.domain.notification.model.Notification;
import com.triptyche.backend.domain.notification.model.NotificationStatus;
import com.triptyche.backend.domain.notification.repository.NotificationRepository;
import com.triptyche.backend.domain.trip.service.TripQueryService;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@RequiredArgsConstructor
public class NotificationService {

  private final NotificationRepository notificationRepository;
  private final TripQueryService tripQueryService;


  /**
   * 경로의 userId는 구 클라이언트 호환을 위해 받기만 한다. 본인 것이 아니면 거부한다.
   */
  @Transactional(readOnly = true)
  public List<NotificationResponse> getActiveNotifications(Long requesterId, Long userId) {
    if (!requesterId.equals(userId)) {
      throw new CustomException(ResultCode.ACCESS_DENIED);
    }
    return notificationRepository.findByUserIdAndStatusNot(userId, NotificationStatus.DELETE)
            .stream()
            .map(notification -> new NotificationResponse(
                    notification.getNotificationId(),
                    notification.getReferenceId(),
                    notification.getMessage().name(),
                    notification.getStatus().name(),
                    notification.getSenderNickname(),
                    notification.getCreatedAt().toString()
            ))
            .toList();
  }

  @Transactional
  public void markAsRead(Long requesterId, Long notificationId) {
    Notification notification = findOwned(requesterId, notificationId);

    if (notification.getStatus() == NotificationStatus.READ) {
      return;
    }

    notification.markAsRead();
  }

  @Transactional(readOnly = true)
  public NotificationDetailResponse getNotificationDetail(Long requesterId, Long notificationId) {
    Notification notification = findOwned(requesterId, notificationId);
    String tripTitle = tripQueryService.getTripTitleById(notification.getReferenceId());

    return new NotificationDetailResponse(
            tripTitle,
            notification.getMessage(),
            notification.getSenderNickname()
    );
  }


  @Transactional
  public void markAsDeleted(Long requesterId, List<Long> notificationIds) {
    List<Notification> notifications = notificationRepository.findAllById(notificationIds);
    // 남의 알림이 하나라도 섞이면 부분 처리 없이 요청 전체를 거부한다.
    if (notifications.stream().anyMatch(n -> !isOwnedBy(n, requesterId))) {
      throw new CustomException(ResultCode.ACCESS_DENIED);
    }

    notifications.stream()
            .filter(n -> n.getStatus() != NotificationStatus.DELETE)
            .forEach(n -> {
              n.markAsDeleted();
              log.debug("[{}] 알림 상태 변화 → {}", n.getNotificationId(), n.getStatus());
            });
  }

  private Notification findOwned(Long requesterId, Long notificationId) {
    Notification notification = notificationRepository.findById(notificationId)
            .orElseThrow(() -> new CustomException(ResultCode.NOTIFICATION_NOT_FOUND));
    if (!isOwnedBy(notification, requesterId)) {
      throw new CustomException(ResultCode.ACCESS_DENIED);
    }
    return notification;
  }

  private static boolean isOwnedBy(Notification notification, Long userId) {
    return notification.getUserId().equals(userId);
  }
}
