package com.triptyche.backend.domain.media.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.ObjectMapper;
import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest.FileInfo;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse;
import com.triptyche.backend.domain.media.service.MediaPresignService;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.repository.UserRepository;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.GlobalExceptionHandler;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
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

@WebMvcTest(PresignedURLController.class)
@Import({GlobalExceptionHandler.class})
@AutoConfigureMockMvc(addFilters = false)
class PresignedURLControllerTest {

  private static final String TEST_EMAIL = "test@example.com";
  private static final String TRIP_KEY = "TRIP_KEY_ABC";

  @Autowired
  private MockMvc mockMvc;

  @MockitoBean
  private MediaPresignService mediaPresignService;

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

  private static List<Long> ids(int count) {
    return LongStream.rangeClosed(1, count).boxed().toList();
  }

  @Nested
  @DisplayName("POST /v1/trips/{tripKey}/presigned-url")
  class Create {

    private String body(int count) throws Exception {
      List<FileInfo> files = IntStream.rangeClosed(1, count)
              .mapToObj(i -> new FileInfo("p" + i + ".jpg", null, null, null))
              .toList();
      return objectMapper.writeValueAsString(new PresignedUrlCreateRequest(files, false));
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("500개 → 200")
    void create_500files_returns200() throws Exception {
      given(mediaPresignService.issuePutUrls(any(User.class), eq(TRIP_KEY), any(PresignedUrlCreateRequest.class)))
              .willReturn(new PresignedUrlResponse(List.of()));

      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(body(500)))
              .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("501개 → 400 INVALID_REQUEST, 서비스 호출 없음")
    void create_501files_returns400() throws Exception {
      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(body(501)))
              .andExpect(status().isBadRequest())
              .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));

      verifyNoInteractions(mediaPresignService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("구 앱 요청(fileName만) → 200")
    void create_legacyBody_returns200() throws Exception {
      given(mediaPresignService.issuePutUrls(any(User.class), eq(TRIP_KEY), any(PresignedUrlCreateRequest.class)))
              .willReturn(new PresignedUrlResponse(List.of()));

      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content("{\"files\":[{\"fileName\":\"a.jpg\"}]}"))
              .andExpect(status().isOk());

      // 새 필드는 모두 선택값이다. allowDuplicates가 없으면 false.
      verify(mediaPresignService).issuePutUrls(any(User.class), eq(TRIP_KEY),
              eq(new PresignedUrlCreateRequest(List.of(new FileInfo("a.jpg", null, null, null)), false)));
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("파일명 256자 → 400")
    void create_longFileName_returns400() throws Exception {
      String name = "a".repeat(252) + ".jpg";
      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(
                              new PresignedUrlCreateRequest(List.of(new FileInfo(name, null, null, null)), false))))
              .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("size 0 → 400")
    void create_zeroSize_returns400() throws Exception {
      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content("{\"files\":[{\"fileName\":\"a.jpg\",\"size\":0}]}"))
              .andExpect(status().isBadRequest());
    }
  }

  @Nested
  @DisplayName("POST /v1/trips/{tripKey}/presigned-url/renew")
  class Renew {

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("500개 → 200")
    void renew_500ids_returns200() throws Exception {
      given(mediaPresignService.renewPutUrls(any(User.class), eq(TRIP_KEY), any(PresignedUrlRenewRequest.class)))
              .willReturn(new PresignedUrlRenewResponse(List.of(), List.of()));

      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url/renew", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(new PresignedUrlRenewRequest(ids(500)))))
              .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("501개 → 400, 서비스 호출 없음")
    void renew_501ids_returns400() throws Exception {
      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url/renew", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(new PresignedUrlRenewRequest(ids(501)))))
              .andExpect(status().isBadRequest())
              .andExpect(jsonPath("$.code").value(ResultCode.INVALID_REQUEST.getCode()));

      verifyNoInteractions(mediaPresignService);
    }

    @Test
    @WithMockUser(username = TEST_EMAIL)
    @DisplayName("빈 목록 → 400")
    void renew_emptyIds_returns400() throws Exception {
      mockMvc.perform(post("/v1/trips/{tripKey}/presigned-url/renew", TRIP_KEY)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content("{\"mediaFileIds\":[]}"))
              .andExpect(status().isBadRequest());
    }
  }
}
