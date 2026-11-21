package com.triptyche.backend.domain.media.controller;

import com.triptyche.backend.domain.media.dto.MediaBatchDeleteRequest;
import com.triptyche.backend.domain.media.dto.MediaBatchEditRequest;
import com.triptyche.backend.domain.media.dto.MediaLocationEditRequest;
import com.triptyche.backend.domain.media.dto.MediaUploadRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingRequest;
import com.triptyche.backend.domain.media.dto.MediaProcessingResponse;
import com.triptyche.backend.domain.media.dto.MediaReprocessRequest;
import com.triptyche.backend.domain.media.dto.TripMediaListResponse;
import com.triptyche.backend.domain.media.dto.UnlocatedMediaResponse;
import com.triptyche.backend.domain.media.dto.UploadStatusResponse;
import com.triptyche.backend.domain.media.service.MediaCommandService;
import com.triptyche.backend.domain.media.service.MediaQueryService;
import com.triptyche.backend.domain.user.model.User;
import com.triptyche.backend.global.auth.CurrentUser;
import com.triptyche.backend.global.common.RestResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/trips/{tripKey}/media-files")
public class MediaMetadataController {

  private final MediaCommandService mediaCommandService;
  private final MediaQueryService mediaQueryService;

  @Tag(name = "3. 여행등록 페이지 API")
  @Operation(summary = "미디어 메타데이터 등록", description = "<a href='https://www.notion"
          + ".so/maristadev/15066958e5b3806ab0d7d567c80c975b?pvs=4' target='_blank'>API 명세서</a>")
  @PostMapping
  public RestResponse<String> processMetadata(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @RequestBody List<MediaUploadRequest> files
  ) {
    mediaCommandService.processAndSaveMetadataBatch(user, tripKey, files);

    return RestResponse.success("등록에 성공했습니다.");
  }

  @Tag(name = "4. 이미지 수정 페이지 API")
  @Operation(summary = "해당 여행 이미지 목록 조회", description = "<a href='https://www.notion"
          + ".so/maristadev/389c7561d6514feba1b5b008909ed9d3?pvs=4' target='_blank'>API 명세서</a>")
  @GetMapping
  public RestResponse<TripMediaListResponse> getTripImages(
          @CurrentUser User user,
          @PathVariable String tripKey) {
    TripMediaListResponse response = mediaQueryService.getTripImages(user, tripKey);
    return RestResponse.success(response);
  }

  @Tag(name = "4. 이미지 수정 페이지 API")
  @Operation(summary = "여러 개 이미지 수정", description = "<a href='https://www.notion"
          + ".so/maristadev/19366958e5b380809038c6c23bd83689?pvs=4' target='_blank'>API 명세서</a>")
  @PatchMapping
  public RestResponse<String> updateMultipleMediaFiles(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody MediaBatchEditRequest request
  ) {
    int updatedCount = mediaCommandService.updateMultipleMediaFiles(user, tripKey, request);
    return RestResponse.success(updatedCount + "개의 이미지 정보가 성공적으로 수정되었습니다.");
  }

  @Tag(name = "4. 이미지 수정 페이지 API")
  @Operation(summary = "여러 개 이미지 삭제", description = "<a href='https://www.notion"
          + ".so/maristadev/19366958e5b380be8918d23a17810f09?pvs=4' target='_blank'>API 명세서</a>")
  @DeleteMapping
  public RestResponse<String> deleteMultipleMediaFiles(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody MediaBatchDeleteRequest request
  ) {
    int deleteCount = mediaCommandService.deleteMultipleMediaFiles(user, tripKey, request);
    return RestResponse.success(deleteCount + "개의 이미지가 성공적으로 삭제되었습니다.");
  }

  @Tag(name = "7. 위치정보 없는 수정 페이지 API")
  @Operation(summary = "위치정보 없는 이미지 조회(Redis)", description = "<a href='https://www.notion"
          + ".so/maristadev/f15de88a76ff49da85d3d970d8e64aff?pvs=4' target='_blank'>API 명세서</a>")
  @GetMapping("/unlocated")
  public RestResponse<List<UnlocatedMediaResponse>> getUnlocatedMedia(
          @CurrentUser User user,
          @PathVariable String tripKey) {
    List<UnlocatedMediaResponse> response = mediaQueryService.getUnlocatedMedia(user, tripKey);
    return RestResponse.success(response);
  }

  @Tag(name = "7. 위치정보 없는 수정 페이지 API")
  @Operation(summary = "위치정보 수정", description = "<a href='https://www.notion"
          + ".so/maristadev/15b66958e5b380a4bbfafbe23b0f28b0?pvs=4' target='_blank'>API 명세서</a>")
  @PatchMapping("/unlocated/{mediaFileId}")
  public RestResponse<String> updateImageLocation(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @PathVariable Long mediaFileId,
          @Valid @RequestBody MediaLocationEditRequest updateMediaFileLocation) {
    mediaCommandService.updateImageLocation(user, tripKey, mediaFileId, updateMediaFileLocation);
    return RestResponse.success("이미지 위치 정보가 업데이트 되었습니다.");
  }

  @Tag(name = "3. 여행등록 페이지 API")
  @Operation(summary = "미디어 처리 요청 — FE PUT 완료 후 워커 트리거", description = "사전 INSERT된 MediaFile을 UPLOADED 전이 + media-processing-stream에 enqueue.")
  @PostMapping("/processing")
  public RestResponse<MediaProcessingResponse> requestProcessing(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody MediaProcessingRequest request) {
    return RestResponse.success(mediaCommandService.requestProcessing(user, tripKey, request));
  }

  @Tag(name = "3. 여행등록 페이지 API")
  @Operation(summary = "FAILED 미디어 재처리", description = "FAILED 행을 UPLOADED로 되돌리고 워커에 다시 enqueue. temp/ 원본이 없으면 SOURCE_MISSING.")
  @PostMapping("/reprocess")
  public RestResponse<MediaProcessingResponse> reprocess(
          @CurrentUser User user,
          @PathVariable String tripKey,
          @Valid @RequestBody MediaReprocessRequest request) {
    return RestResponse.success(mediaCommandService.reprocess(user, tripKey, request));
  }

  @Tag(name = "3. 여행등록 페이지 API")
  @Operation(summary = "업로드 상태 동기화", description = "페이지 진입/재진입 시 미처리 미디어 상태 일괄 조회. STOMP 손실 대비 안전망.")
  @GetMapping("/upload-status")
  public RestResponse<UploadStatusResponse> getUploadStatus(
          @CurrentUser User user,
          @PathVariable String tripKey) {
    return RestResponse.success(mediaQueryService.getUploadStatus(user, tripKey));
  }
}
