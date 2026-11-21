package com.triptyche.backend.domain.user.controller;

import com.triptyche.backend.domain.user.dto.UpdateNickNameRequest;
import com.triptyche.backend.domain.user.dto.UserStatsResponse;
import com.triptyche.backend.domain.user.dto.UserSummaryResponse;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.domain.user.service.UserService;
import com.triptyche.backend.domain.user.service.UserStatsService;
import com.triptyche.backend.global.auth.CurrentUser;
import com.triptyche.backend.global.common.RestResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "1. 메인 페이지 API")
@RestController
@RequestMapping("/v1")
@RequiredArgsConstructor
public class UserController {

  private final UserService userService;
  private final UserStatsService userStatsService;

  @Operation(summary = "사용자 요약 정보 조회", description = "<a href='https://www.notion"
          + ".so/maristadev/1ca66958e5b380478db5da52e40aa8d8?pvs=4' target='_blank'>API 명세서</a>")
  @GetMapping("/users/me/summary")
  @PreAuthorize("isAuthenticated()")
  public RestResponse<UserSummaryResponse> getUserSummary(@CurrentUser User user) {
    UserSummaryResponse summary = userService.getUserSummary(user);
    return RestResponse.success(summary);
  }

  @Operation(summary = "사용자 통계 조회", description = "마이 페이지 통계 — 접근 가능한 여행 전체의 사진·국가·날짜별 집계")
  @GetMapping("/users/me/stats")
  @PreAuthorize("isAuthenticated()")
  public RestResponse<UserStatsResponse> getUserStats(@CurrentUser User user) {
    return RestResponse.success(userStatsService.getUserStats(user));
  }


  @Operation(summary = "사용자 닉네임 업데이트", description = "<a href='https://www.notion"
          + ".so/maristadev/865a54c429e649fe8646be7da6954a4a?pvs=4' target='_blank'>API 명세서</a>")
  @PatchMapping("/users/me")
  public RestResponse<String> updateNickName(
          @CurrentUser User user,
          @Valid @RequestBody UpdateNickNameRequest updateRequest) {

    userService.updateUserNickName(user, updateRequest.nickname());
    return RestResponse.success("닉네임이 성공적으로 등록되었습니다.");
  }

  @Operation(summary = "닉네임 중복 확인", description = "<a href='https://www.notion"
          + ".so/maristadev/17766958e5b380afad4ef68810296b0b?pvs=4' target='_blank'>API 명세서</a>")
  @GetMapping("/nicknames")
  public RestResponse<String> checkNicknameAvailability(@RequestParam("nickname") String nickname) {
    userService.validateAndCheckNickname(nickname);
    return RestResponse.success("사용 가능한 닉네임입니다.");
  }
}
