package com.triptyche.backend.domain.media.controller;

import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewRequest;
import com.triptyche.backend.domain.media.dto.PresignedUrlRenewResponse;
import com.triptyche.backend.domain.media.dto.PresignedUrlResponse;
import com.triptyche.backend.domain.media.service.MediaPresignService;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.global.auth.CurrentUser;
import com.triptyche.backend.global.common.RestResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@Tag(name = "3. 여행등록 페이지 API")
@RequestMapping("/v1/trips")
public class PresignedURLController {

  private final MediaPresignService mediaPresignService;

  @Operation(summary = "Presigned URL 요청", description = "<a href='https://www.notion"
          + ".so/maristadev/15066958e5b380cb92cec07208539ca8?pvs=4' target='_blank'>API 명세서</a>")
  @PostMapping("{tripKey}/presigned-url")
  public RestResponse<PresignedUrlResponse> generatePresignedUrl(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody PresignedUrlCreateRequest request) {

    return RestResponse.success(mediaPresignService.issuePutUrls(user, tripKey, request));
  }

  @Operation(summary = "Presigned URL 재서명",
          description = "처리 요청 전인 미디어의 같은 키로 PUT URL을 다시 발급한다. 새 행을 만들지 않는다.")
  @PostMapping("{tripKey}/presigned-url/renew")
  public RestResponse<PresignedUrlRenewResponse> renewPresignedUrl(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody PresignedUrlRenewRequest request) {

    return RestResponse.success(mediaPresignService.renewPutUrls(user, tripKey, request));
  }
}
