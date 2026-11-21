"""기존 사진의 표지용 썸네일을 만들고 thumbnail_key를 채우는 일회성 스크립트.

워커가 새 사진에 하는 일과 같은 썸네일을 만든다. 같은 결과를 보장하려고 규칙을 다시 쓰지 않고
워커 코드(/app/main.py)의 create_thumbnail을 그대로 불러 쓴다.
  짧은 변 800px(원본이 더 작으면 그대로), 긴 변 1920px 이하, WebP 품질 80, Cache-Control 지정

대상: thumbnail_key IS NULL, 상태 PROCESSED·LEGACY, media_link가 processed/ 또는 images/ 아래의 .webp
제외: seed/(게스트 데모 원본 — 여러 게스트 복사본이 공유하고 삭제 규칙이 다르다), originals/(변환 안 된 원본)
썸네일 키: 본 키의 .webp 앞에 _thumb (processed/12/uuid.webp → processed/12/uuid_thumb.webp)

워커 컨테이너 안에서 실행한다(/app/main.py와 환경변수가 거기 있다).
  1) 대상 확인(dry-run, 아무것도 쓰지 않는다)
     docker exec -i triptyche-image-worker python - < image-worker/scripts/backfill_thumbnails.py
  2) 한 장으로 시험
     docker exec -i triptyche-image-worker python - --apply --limit 1 < image-worker/scripts/backfill_thumbnails.py
  3) 전체 적용. 오래 걸리므로 컨테이너 안에 복사해 백그라운드로 돌린다(SSH가 끊겨도 계속된다).
     docker cp image-worker/scripts/backfill_thumbnails.py triptyche-image-worker:/tmp/
     docker exec -d triptyche-image-worker sh -c 'python -u /tmp/backfill_thumbnails.py --apply > /tmp/backfill.log 2>&1'
     docker exec triptyche-image-worker tail -3 /tmp/backfill.log

중간에 멈춰도 다시 돌리면 남은 행만 처리한다(thumbnail_key IS NULL만 고른다).
"""

import argparse
import sys
import time

sys.path.insert(0, "/app")
import main as worker  # noqa: E402 — 워커의 설정·클라이언트·썸네일 함수를 그대로 쓴다

TARGET_PREFIXES = ("processed/", "images/")
PROGRESS_EVERY = 100


def link_prefix():
    return f"{worker.OCI_S3_ENDPOINT}/{worker.OCI_BUCKET_NAME}/"


def fetch_targets(conn, limit):
    prefix = link_prefix()
    sql = (
        "SELECT media_file_id, media_link FROM media_file "
        "WHERE thumbnail_key IS NULL AND processing_status IN ('PROCESSED', 'LEGACY') "
        "AND (media_link LIKE %s OR media_link LIKE %s) AND media_link LIKE %s "
        "ORDER BY media_file_id DESC"  # 최근 여행부터: 지금 보는 표지가 먼저 가벼워진다
    )
    params = [prefix + "processed/%", prefix + "images/%", "%.webp"]
    if limit:
        sql += " LIMIT %s"
        params.append(limit)
    with conn.cursor() as cursor:
        cursor.execute(sql, params)
        rows = cursor.fetchall()

    targets = []
    for row in rows:
        key = row["media_link"][len(prefix):]
        if key.startswith(TARGET_PREFIXES) and key.endswith(".webp"):
            targets.append((row["media_file_id"], key))
    return targets


def save_thumbnail_key(conn, media_file_id, thumb_key):
    """반영된 행 수를 돌려준다. 0이면 그새 행이 지워졌거나 다른 실행이 이미 채운 것이다."""
    with conn.cursor() as cursor:
        affected = cursor.execute(
            "UPDATE media_file SET thumbnail_key = %s WHERE media_file_id = %s AND thumbnail_key IS NULL",
            (thumb_key, media_file_id),
        )
    conn.commit()
    return affected


def row_exists(conn, media_file_id):
    with conn.cursor() as cursor:
        cursor.execute("SELECT 1 FROM media_file WHERE media_file_id = %s", (media_file_id,))
        return cursor.fetchone() is not None


def process_one(s3, conn, media_file_id, key):
    """'done' | 'missing' | 'failed' | 'gone' 중 하나를 돌려준다."""
    try:
        body = s3.get_object(Bucket=worker.OCI_BUCKET_NAME, Key=key)["Body"].read()
    except worker.ClientError as e:
        code = e.response.get("Error", {}).get("Code", "")
        return "missing" if code in ("404", "NoSuchKey", "NotFound") else "failed"

    img = worker.decode_image(body)
    thumb_key = worker.create_thumbnail(s3, media_file_id, img, key)  # 실패하면 None(워커가 경고 로그를 남긴다)
    if thumb_key is None:
        return "failed"

    if save_thumbnail_key(conn, media_file_id, thumb_key) == 1:
        return "done"
    if not row_exists(conn, media_file_id):
        # 처리하는 사이 사진이 삭제됐다. 방금 만든 썸네일은 고아 객체가 되므로 지운다.
        s3.delete_object(Bucket=worker.OCI_BUCKET_NAME, Key=thumb_key)
        return "gone"
    return "done"  # 다른 실행이 같은 키로 이미 채웠다


def main():
    parser = argparse.ArgumentParser(description="기존 사진 썸네일 일괄 생성")
    parser.add_argument("--apply", action="store_true", help="실제로 만든다. 없으면 dry-run")
    parser.add_argument("--limit", type=int, default=0, help="이 개수만 처리한다(0 = 전체)")
    parser.add_argument("--sleep", type=float, default=0.05, help="한 장마다 쉬는 초. 운영 워커 부하를 줄인다")
    args = parser.parse_args()

    conn = worker.get_db_connection()
    try:
        targets = fetch_targets(conn, args.limit)
        by_prefix = {p: sum(1 for _, k in targets if k.startswith(p)) for p in TARGET_PREFIXES}
        print(f"대상 {len(targets)}건 {by_prefix}", flush=True)
        if not args.apply:
            for media_file_id, key in targets[:3]:
                print(f"[샘플] {media_file_id}: {key} -> {worker.build_thumb_key(key)}")
            print("dry-run이라 아무것도 쓰지 않았다. 만들려면 --apply를 붙인다.")
            return 0

        s3 = worker.get_s3_client()
        counts = {"done": 0, "missing": 0, "failed": 0, "gone": 0}
        started = time.time()
        for i, (media_file_id, key) in enumerate(targets, 1):
            try:
                result = process_one(s3, conn, media_file_id, key)
            except Exception as e:  # noqa: BLE001 — 한 장 실패로 전체를 멈추지 않는다
                result = "failed"
                print(f"[fail] {media_file_id} {key}: {e}", flush=True)
            counts[result] += 1
            if result in ("missing", "failed"):
                print(f"[{result}] {media_file_id} {key}", flush=True)
            if i % PROGRESS_EVERY == 0 or i == len(targets):
                print(f"... {i}/{len(targets)} {counts} {time.time() - started:.0f}s", flush=True)
            if args.sleep:
                time.sleep(args.sleep)

        print(f"완료 — {counts}", flush=True)
        return 1 if counts["failed"] else 0
    finally:
        conn.close()


if __name__ == "__main__":
    sys.exit(main())
