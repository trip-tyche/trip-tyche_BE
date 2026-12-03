package com.triptyche.backend.domain.media.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.ObjectMapper;
import com.triptyche.backend.domain.media.dto.MediaProcessingRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingResponse;
import com.triptyche.backend.domain.media.dto.MediaReprocessRequest;
import com.triptyche.backend.domain.media.service.MediaCommandService;
import com.triptyche.backend.domain.media.service.MediaQueryService;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.repository.UserRepository;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.GlobalExceptionHandler;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@WebMvcTest(MediaMetadataController.class)
@Import({GlobalExceptionHandler.class})
@AutoConfigureMockMvc(addFilters = false)
class MediaMetadataControllerTest {

  private static final String TEST_EMAIL = "test@example.com";
  private static final String TRIP_KEY = "TRIP_KEY_ABC";

  @Autowired
  private MockMvc mockMvc;

  @MockitoBean
  private MediaCommandService mediaCommandService;
  @MockitoBean
  private MediaQueryService mediaQueryService;
  // CurrentUserArgumentResolver가 내부적으로 UserRepository를 사용하므로 MockitoBean 등록 필요
  @MockitoBean
  private UserRepository userRepository;

  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    User mockUser = User.builder()
        .userId(1L)
        .userName("테스트유저")
        .userNickName("닉네임")
        .userEmail(TEST_EMAIL)
        .provider("google")
        .build();
    given(userRepository.findByUserEmail(TEST_EMAIL)).willReturn(Optional.of(mockUser));
  }

  private ResultActions postJson(String path, Object body) throws Exception {
    return mockMvc.perform(post(path, TRIP_KEY)
        .contentType(MediaType.APPLICATION_JSON)
        .content(objectMapper.writeValueAsString(body)));
  }

  private List<MediaProcessingRequest.Item> processingItems(int count) {
    return LongStream.rangeClosed(1, count)
        .mapToObj(id -> new MediaProcessingRequest.Item(id, "2024-01-01T12:00:00", 37.5, 127.0))
        .toList();
  }

  @Nested
  @DisplayName("POST /v1/trips/{tripKey}/media-files/processing — 요청 검증")
  class RequestProcessingValidation {

    private static final String PATH = "/v1/trips/{tripKey}/media-files/processing";

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("items가 null이면 400")
    void nullItems_returns400() throws Exception {
      Map<String, Object> body = new HashMap<>();
      body.put("items", null);

      postJson(PATH, body)
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("items가 빈 목록이면 400")
    void emptyItems_returns400() throws Exception {
      postJson(PATH, Map.of("items", Collections.emptyList()))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("items가 501개면 400")
    void tooManyItems_returns400() throws Exception {
      postJson(PATH, new MediaProcessingRequest(processingItems(501)))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("items가 500개면 통과한다")
    void maxItems_returns200() throws Exception {
      given(mediaCommandService.requestProcessing(any(User.class), eq(TRIP_KEY), any()))
          .willReturn(new MediaProcessingResponse(List.of()));

      postJson(PATH, new MediaProcessingRequest(processingItems(500)))
          .andExpect(status().isOk());
    }
  }

  @Nested
  @DisplayName("POST /v1/trips/{tripKey}/media-files/reprocess — 요청 검증")
  class ReprocessValidation {

    private static final String PATH = "/v1/trips/{tripKey}/media-files/reprocess";

    private List<Long> ids(int count) {
      return LongStream.rangeClosed(1, count).boxed().toList();
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("mediaFileIds가 null이면 400")
    void nullIds_returns400() throws Exception {
      Map<String, Object> body = new HashMap<>();
      body.put("mediaFileIds", null);

      postJson(PATH, body)
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("mediaFileIds가 빈 목록이면 400")
    void emptyIds_returns400() throws Exception {
      postJson(PATH, new MediaReprocessRequest(List.of()))
          .andExpect(status().isBadRequest());
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("mediaFileIds가 101개면 400")
    void tooManyIds_returns400() throws Exception {
      postJson(PATH, new MediaReprocessRequest(ids(101)))
          .andExpect(status().isBadRequest());
      verifyNoInteractions(mediaCommandService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("정상 요청이면 서비스 응답을 그대로 돌려준다")
    void validRequest_returns200() throws Exception {
      given(mediaCommandService.reprocess(any(User.class), eq(TRIP_KEY), any()))
          .willReturn(new MediaProcessingResponse(List.of(
              new MediaProcessingResponse.Item(101L, null, null, MediaProcessingResponse.SOURCE_MISSING_STATUS))));

      postJson(PATH, new MediaReprocessRequest(ids(100)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.items[0].mediaFileId").value(101))
          .andExpect(jsonPath("$.data.items[0].status").value("SOURCE_MISSING"));
    }
  }
}
