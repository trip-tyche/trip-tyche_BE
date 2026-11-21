-- 업로드 원본의 형식·크기. API 배포 전에 운영 DB에 먼저 적용한다(prod ddl-auto: validate).
ALTER TABLE media_file
    ADD COLUMN content_type  VARCHAR(50) NULL,
    ADD COLUMN original_size BIGINT      NULL;
