package com.triptyche.backend.domain.media.service;

import com.triptyche.backend.domain.media.dto.PresignedUrlCreateRequest.FileInfo;
import com.triptyche.backend.global.common.ResultCode;
import com.triptyche.backend.global.exception.CustomException;
import java.util.Locale;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * presign 요청 파일의 형식·크기 규칙.
 * 확장자 목록과 크기 상한은 프론트 uploadValidation.ts(SUPPORTED_EXTENSION, MAX_UPLOAD_FILE_BYTES)와 같아야 한다.
 */
@Slf4j
final class MediaUploadPolicy {

  static final long MAX_FILE_BYTES = 50L * 1024 * 1024;

  private static final String DEFAULT_EXTENSION = "jpg";

  // 허용 확장자 → 표준 contentType
  private static final Map<String, String> CONTENT_TYPES = Map.of(
          "jpg", "image/jpeg",
          "jpeg", "image/jpeg",
          "png", "image/png",
          "heic", "image/heic",
          "heif", "image/heif",
          "webp", "image/webp");

  private MediaUploadPolicy() {
  }

  /** 허용 밖 확장자는 UNSUPPORTED_FILE_EXTENSION, 50MB 초과는 FILE_TOO_LARGE. */
  static void validate(FileInfo file) {
    String extension = extensionOf(file.fileName());
    if (!CONTENT_TYPES.containsKey(extension)) {
      // 파일명에는 개인정보가 섞일 수 있어 확장자만 남긴다.
      log.warn("[presign] 지원하지 않는 확장자 거부: ext={}", extension);
      throw new CustomException(ResultCode.UNSUPPORTED_FILE_EXTENSION);
    }
    if (file.size() != null && file.size() > MAX_FILE_BYTES) {
      throw new CustomException(ResultCode.FILE_TOO_LARGE);
    }
  }

  /** 마지막 '.' 뒤를 소문자로. 확장자가 없으면 jpg. */
  static String extensionOf(String fileName) {
    if (fileName == null) return DEFAULT_EXTENSION;
    int dot = fileName.lastIndexOf('.');
    if (dot < 0 || dot == fileName.length() - 1) return DEFAULT_EXTENSION;
    return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  /**
   * 서명할 contentType. 서버가 확정한다.
   * 구 앱은 fileName만 보내고(size·contentType 둘 다 없음) 응답의 contentType을 모른 채 file.type으로 PUT한다.
   * 서명하면 HEIC처럼 file.type이 비는 파일이 403이 되므로 null을 돌려 서명하지 않는다.
   * 그 밖에는 요청 값이 허용 형식이면 그 값, 비었거나 허용 밖이면 확장자의 표준값이다.
   */
  static String resolveContentType(FileInfo file) {
    if (file.size() == null && file.contentType() == null) {
      return null;
    }
    if (file.contentType() != null) {
      String normalized = file.contentType().trim().toLowerCase(Locale.ROOT);
      if (CONTENT_TYPES.containsValue(normalized)) {
        return normalized;
      }
    }
    return CONTENT_TYPES.get(extensionOf(file.fileName()));
  }
}
