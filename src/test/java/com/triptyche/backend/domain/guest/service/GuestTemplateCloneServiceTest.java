package com.triptyche.backend.domain.guest.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

import com.triptyche.backend.domain.media.model.MediaFile;
import com.triptyche.backend.domain.media.model.ProcessingStatus;
import com.triptyche.backend.domain.media.repository.MediaFileRepository;
import com.triptyche.backend.domain.trip.model.PinPoint;
import com.triptyche.backend.domain.trip.model.Trip;
import com.triptyche.backend.domain.trip.repository.PinPointRepository;
import com.triptyche.backend.domain.trip.repository.TripRepository;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.repository.UserRepository;
import com.triptyche.backend.global.config.GuestProperties;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GuestTemplateCloneServiceTest {

    private static final String TEMPLATE_EMAIL = "template@triptyche.com";
    private static final String SHARE_TARGET_TITLE = "공유용 여행";

    @Mock private UserRepository userRepository;
    @Mock private TripRepository tripRepository;
    @Mock private PinPointRepository pinPointRepository;
    @Mock private MediaFileRepository mediaFileRepository;

    @Captor private ArgumentCaptor<List<MediaFile>> mediaFilesCaptor;

    private GuestTemplateCloneService service;

    @BeforeEach
    void setUp() {
        service = new GuestTemplateCloneService(
                userRepository,
                tripRepository,
                pinPointRepository,
                mediaFileRepository,
                new GuestProperties(TEMPLATE_EMAIL, SHARE_TARGET_TITLE));
    }

    @Test
    @DisplayName("cloneForGuest() — 복사된 미디어 row는 processingStatus=LEGACY (null이면 upload-status 조회가 NPE)")
    void cloneForGuest_clonedMediaFilesAreLegacy() {
        User templateUser = User.builder().userId(1L).userEmail(TEMPLATE_EMAIL).build();
        User guestUser = User.builder().userId(2L).userEmail("guest_abc@triptyche.com").build();
        Trip templateTrip = Trip.builder().tripId(100L).tripTitle("도쿄").user(templateUser).build();

        MediaFile templateMf = MediaFile.builder()
                .mediaFileId(1000L)
                .trip(templateTrip)
                .mediaType("image/webp")
                .mediaLink("https://s3/bucket/seed/tokyo/1.webp")
                .mediaKey("seed/tokyo/1.webp")
                .latitude(35.0)
                .longitude(139.0)
                .processingStatus(ProcessingStatus.LEGACY)
                .build();
        PinPoint templatePin = PinPoint.builder()
                .pinPointId(500L)
                .trip(templateTrip)
                .latitude(35.0)
                .longitude(139.0)
                .mediaFiles(List.of(templateMf))
                .build();

        given(userRepository.findByUserEmail(TEMPLATE_EMAIL)).willReturn(Optional.of(templateUser));
        given(tripRepository.findAllByUser(templateUser)).willReturn(List.of(templateTrip));
        given(pinPointRepository.findByTripTripId(100L)).willReturn(List.of(templatePin));

        service.cloneForGuest(guestUser);

        then(mediaFileRepository).should().saveAll(mediaFilesCaptor.capture());
        assertThat(mediaFilesCaptor.getValue())
                .hasSize(1)
                .allSatisfy(mf -> {
                    assertThat(mf.getProcessingStatus()).isEqualTo(ProcessingStatus.LEGACY);
                    assertThat(mf.getTempKey()).isNull();
                    assertThat(mf.getMediaKey()).isEqualTo("seed/tokyo/1.webp");
                });
        then(tripRepository).should().save(any(Trip.class));
    }
}
