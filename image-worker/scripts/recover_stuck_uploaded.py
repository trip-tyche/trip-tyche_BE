"""UPLOADED에 멈춘 사진 행을 워커의 성공 메시지로 복구하는 일회성 스크립트.

배경: 워커는 변환(processed/...webp)을 끝내고 media-processed-stream에 결과를 발행했지만,
API가 processedAt 파싱 오류로 그 결과를 DB에 반영하지 못해 행이 UPLOADED·processed_at NULL로 남았다.
이 스크립트는 스트림에 남은 성공 메시지를 읽어, API의 applyProcessedResult가 했을 갱신을 그대로 재현한다.

  processing_status = 'PROCESSED'
  processed_at      = OffsetDateTime.parse(processedAt).toLocalDateTime() (오프셋 없이 벽시계 시각만 취함)
  media_link        = {OCI_S3_ENDPOINT}/{OCI_BUCKET_NAME}/{final_key}
  failure_reason    = NULL

하지 않는 일: thumbnail_key 설정(썸네일이 없다), 이벤트·알림 발행.

복구 대상: processing_status='UPLOADED' AND processed_at IS NULL AND final_key IS NOT NULL
선별 조건: 스트림에 같은 final_key의 성공 메시지가 있고, S3에 그 객체가 실제로 있는 행만.

필요 환경변수:
  REDIS_HOST, REDIS_PORT, REDIS_PASSWORD
  DB_HOST, DB_PORT, DB_NAME, DB_USER, DB_PASSWORD
  OCI_ACCESS_KEY, OCI_SECRET_KEY, OCI_S3_ENDPOINT, OCI_BUCKET_NAME

사용 순서(워커 컨테이너 안에서 실행한다):
  1) 대상만 확인한다(기본값은 dry-run, 아무것도 쓰지 않는다).
     docker exec -i triptyche-image-worker python - < image-worker/scripts/recover_stuck_uploaded.py
  2) 범위를 줄여 확인하려면 --trip-id를 쓴다(여러 번 지정 가능).
     docker exec -i triptyche-image-worker python - --trip-id 223 < image-worker/scripts/recover_stuck_uploaded.py
  3) 실제로 반영한다. 한 트랜잭션이며, 갱신 건수가 계획과 다르면 롤백하고 비정상 종료한다.
     --expect로 dry-run에서 확인한 건수를 함께 넘기면, 그사이 대상이 달라졌을 때 쓰지 않고 멈춘다.
     docker exec -i triptyche-image-worker python - --trip-id 223 --trip-id 224 --expect 157 --apply < image-worker/scripts/recover_stuck_uploaded.py

반영 뒤 다시 실행하면 후보가 0건이다(멱등).
"""

import argparse
import os
import sys
from collections import Counter, defaultdict
from datetime import datetime

PROCESSED_STREAM_KEY = "media-processed-stream"
STREAM_PAGE_SIZE = 1000
SAMPLE_COUNT = 3
REASON_ID_LIMIT = 10

REQUIRED_ENV = (
    "REDIS_HOST",
    "DB_HOST", "DB_NAME", "DB_USER", "DB_PASSWORD",
    "OCI_ACCESS_KEY", "OCI_SECRET_KEY", "OCI_S3_ENDPOINT", "OCI_BUCKET_NAME",
)

REASON_NO_MESSAGE = "스트림에 성공 메시지 없음"
REASON_KEY_MISMATCH = "메시지 finalKey가 행의 final_key와 다름"
REASON_BAD_TIME = "processedAt 파싱 실패"
REASON_S3_MISSING = "S3에 변환본 없음"
REASON_S3_ERROR = "S3 확인 실패"


def get_redis_client():
    import redis

    return redis.Redis(
        host=os.environ["REDIS_HOST"],
        port=int(os.environ.get("REDIS_PORT", 6379)),
        password=os.environ.get("REDIS_PASSWORD") or None,
        decode_responses=True,
        socket_timeout=15,
    )


def get_s3_client():
    import boto3
    from botocore.config import Config

    return boto3.client(
        "s3",
        endpoint_url=os.environ["OCI_S3_ENDPOINT"],
        aws_access_key_id=os.environ["OCI_ACCESS_KEY"],
        aws_secret_access_key=os.environ["OCI_SECRET_KEY"],
        config=Config(signature_version="s3v4"),
    )


def get_db_connection():
    import pymysql

    return pymysql.connect(
        host=os.environ["DB_HOST"],
        port=int(os.environ.get("DB_PORT", 3306)),
        db=os.environ["DB_NAME"],
        user=os.environ["DB_USER"],
        password=os.environ["DB_PASSWORD"],
        charset="utf8mb4",
        cursorclass=pymysql.cursors.DictCursor,
    )


def build_media_link(endpoint, bucket, key):
    # S3KeyResolver.buildUrl과 같은 규칙이다: endpoint + "/" + bucket + "/" + key
    return f"{endpoint}/{bucket}/{key}"


def parse_processed_at(value):
    """OffsetDateTime.parse(..).toLocalDateTime()과 같다. 오프셋은 버리고 적힌 시각 그대로 쓴다(워커는 +00:00)."""
    return datetime.fromisoformat(value).replace(tzinfo=None)


def trip_filter_sql(trip_ids):
    if not trip_ids:
        return "", []
    return f" AND trip_id IN ({', '.join(['%s'] * len(trip_ids))})", list(trip_ids)


def fetch_candidates(conn, trip_ids):
    where_trip, params = trip_filter_sql(trip_ids)
    with conn.cursor() as cursor:
        cursor.execute(
            "SELECT media_file_id, trip_id, final_key, media_link FROM media_file "
            "WHERE processing_status = 'UPLOADED' AND processed_at IS NULL AND final_key IS NOT NULL"
            + where_trip + " ORDER BY media_file_id",
            params,
        )
        return list(cursor.fetchall())


def count_uploaded(conn, trip_ids=None, stuck_only=False):
    sql = "SELECT COUNT(*) AS cnt FROM media_file WHERE processing_status = 'UPLOADED'"
    params = []
    if stuck_only:
        where_trip, params = trip_filter_sql(trip_ids)
        sql += " AND processed_at IS NULL AND final_key IS NOT NULL" + where_trip
    with conn.cursor() as cursor:
        cursor.execute(sql, params)
        return cursor.fetchone()["cnt"]


def verify_link_prefix(conn, endpoint, bucket):
    """기존 PROCESSED 행의 media_link가 우리가 만들 접두사와 같은 형식인지 확인한다."""
    prefix = f"{endpoint}/{bucket}/"
    with conn.cursor() as cursor:
        cursor.execute(
            "SELECT media_file_id, media_link FROM media_file "
            "WHERE processing_status = 'PROCESSED' AND media_link LIKE %s "
            "ORDER BY media_file_id DESC LIMIT 1",
            ("%/processed/%",),
        )
        ref = cursor.fetchone()

    if ref is None:
        print("중단: 비교할 기존 PROCESSED 행(media_link에 /processed/ 포함)이 없어 URL 형식을 검증할 수 없다.")
        return False
    if not ref["media_link"].startswith(prefix + "processed/"):
        print("중단: 만들 media_link 접두사가 기존 PROCESSED 행과 다르다.")
        print(f"  만들 접두사 : {prefix}processed/")
        print(f"  기존 행     : media_file_id={ref['media_file_id']} media_link={ref['media_link']}")
        print("  OCI_S3_ENDPOINT, OCI_BUCKET_NAME 환경변수를 API와 같은 값으로 맞춘 뒤 다시 실행한다.")
        return False
    print(f"URL 형식 확인 — 기존 행 {ref['media_file_id']}의 접두사와 일치: {prefix}")
    return True


def scan_success_messages(r, wanted):
    """스트림을 XRANGE로 끝까지 읽어 후보 행별 최신 성공 메시지를 모은다.

    wanted: {media_file_id: final_key}. 후보가 아닌 항목은 버려 스트림이 커도 메모리가 늘지 않는다.
    반환: (matched {id: processedAt 원문}, mismatched {id}, 읽은 항목 수)
    FAILED 메시지와 mediaFileId 없는 항목(init 등)은 무시한다.
    """
    matched = {}
    mismatched = set()
    scanned = 0
    last = "-"
    while True:
        entries = r.xrange(PROCESSED_STREAM_KEY, min=last, max="+", count=STREAM_PAGE_SIZE)
        # min은 포함 범위라 직전 페이지의 마지막 항목이 다시 온다. 서버 버전에 기대지 않고 직접 걸러낸다.
        entries = [e for e in entries if e[0] != last]
        if not entries:
            break
        for entry_id, fields in entries:
            scanned += 1
            raw_id = fields.get("mediaFileId")
            if raw_id is None or fields.get("status") == "FAILED":
                continue
            try:
                media_file_id = int(raw_id)
            except ValueError:
                continue
            if media_file_id not in wanted:
                continue
            if fields.get("finalKey") != wanted[media_file_id]:
                mismatched.add(media_file_id)
                continue
            matched[media_file_id] = fields.get("processedAt")  # 뒤에 오는 메시지가 앞의 것을 덮어쓴다
        last = entries[-1][0]
    return matched, mismatched, scanned


def check_object(s3, bucket, key):
    """객체가 있으면 None, 없거나 확인 실패면 사유를 돌려준다."""
    try:
        s3.head_object(Bucket=bucket, Key=key)
        return None
    except Exception as e:  # noqa: BLE001 — 한 객체 실패로 전체를 멈추지 않는다
        code = str(getattr(e, "response", {}).get("Error", {}).get("Code", ""))
        if code in ("404", "NoSuchKey", "NotFound"):
            return REASON_S3_MISSING
        return f"{REASON_S3_ERROR}({code or e})"


def build_plan(candidates, matched, mismatched, check, endpoint, bucket):
    """후보 중 실제로 갱신할 행을 고른다. 반환: (plan, skipped {사유: [id]}, 메시지 매칭 수, S3 확인 통과 수)"""
    plan = []
    skipped = defaultdict(list)
    message_ok = s3_ok = 0
    for row in candidates:
        media_file_id = row["media_file_id"]
        if media_file_id not in matched:
            reason = REASON_KEY_MISMATCH if media_file_id in mismatched else REASON_NO_MESSAGE
            skipped[reason].append(media_file_id)
            continue
        message_ok += 1

        try:
            processed_at = parse_processed_at(matched[media_file_id])
        except (TypeError, ValueError):
            skipped[REASON_BAD_TIME].append(media_file_id)
            continue

        reason = check(row["final_key"])
        if reason:
            skipped[reason].append(media_file_id)
            continue
        s3_ok += 1

        plan.append({
            "media_file_id": media_file_id,
            "trip_id": row["trip_id"],
            "processed_at": processed_at,
            "old_link": row["media_link"],
            "new_link": build_media_link(endpoint, bucket, row["final_key"]),
        })
    return plan, skipped, message_ok, s3_ok


def print_report(candidates, scanned, message_ok, s3_ok, plan, skipped):
    skipped_total = sum(len(ids) for ids in skipped.values())
    print(f"스트림 {PROCESSED_STREAM_KEY}: {scanned}개 항목 확인")
    print(f"후보 {len(candidates)} / 성공 메시지 매칭 {message_ok} / S3 확인 통과 {s3_ok} / 건너뜀 {skipped_total}")
    for reason, ids in skipped.items():
        shown = ", ".join(str(i) for i in ids[:REASON_ID_LIMIT])
        more = f" 외 {len(ids) - REASON_ID_LIMIT}건" if len(ids) > REASON_ID_LIMIT else ""
        print(f"  건너뜀 — {reason}: {len(ids)}건 (id: {shown}{more})")

    print(f"갱신 예정 {len(plan)}건, trip_id별:")
    for trip_id, count in sorted(Counter(p["trip_id"] for p in plan).items()):
        print(f"  trip_id={trip_id}: {count}건")

    for p in plan[:SAMPLE_COUNT]:
        print(f"[샘플] media_file_id={p['media_file_id']} trip_id={p['trip_id']}")
        print("       processing_status: UPLOADED -> PROCESSED, failure_reason -> NULL")
        print(f"       processed_at     : NULL -> {p['processed_at']}")
        print(f"       media_link       : {p['old_link']}")
        print(f"                       -> {p['new_link']}")


def apply_plan(conn, plan):
    """한 트랜잭션으로 반영한다. 갱신 건수가 계획과 다르면 롤백하고 1을 돌려준다."""
    conn.begin()
    try:
        affected = 0
        unexpected = []
        with conn.cursor() as cursor:
            for p in plan:
                n = cursor.execute(
                    "UPDATE media_file SET processing_status = 'PROCESSED', processed_at = %s, "
                    "media_link = %s, failure_reason = NULL "
                    "WHERE media_file_id = %s AND processing_status = 'UPLOADED'",
                    (p["processed_at"], p["new_link"], p["media_file_id"]),
                )
                affected += n
                if n != 1:
                    unexpected.append(p["media_file_id"])

        if affected != len(plan):
            conn.rollback()
            print(f"중단: 갱신 {affected}건이 계획 {len(plan)}건과 다르다. 롤백했다. 갱신되지 않은 id: {unexpected[:REASON_ID_LIMIT]}")
            return 1
        conn.commit()
    except Exception as e:  # noqa: BLE001 — 어떤 오류든 일부만 반영된 채 남기지 않는다
        conn.rollback()
        print(f"중단: 반영 중 오류로 롤백했다 — {e}", file=sys.stderr)
        return 1

    print(f"반영 완료 — {affected}건을 PROCESSED로 갱신했다.")
    return 0


def main():
    parser = argparse.ArgumentParser(description="UPLOADED에 멈춘 사진 행을 워커 성공 메시지로 복구")
    parser.add_argument("--apply", action="store_true", help="실제로 반영한다. 없으면 dry-run")
    parser.add_argument("--trip-id", type=int, action="append", help="이 trip_id만 대상으로 한다(여러 번 지정 가능)")
    parser.add_argument("--expect", type=int, help="갱신 예정 건수가 이 값과 다르면 쓰지 않고 멈춘다")
    args = parser.parse_args()

    missing = [name for name in REQUIRED_ENV if not os.environ.get(name)]
    if missing:
        print(f"중단: 환경변수가 없다 — {', '.join(missing)}", file=sys.stderr)
        return 1

    endpoint = os.environ["OCI_S3_ENDPOINT"]
    bucket = os.environ["OCI_BUCKET_NAME"]
    scope = f"trip_id={args.trip_id}" if args.trip_id else "전체 trip"
    print(f"모드: {'적용(--apply)' if args.apply else 'dry-run(아무것도 쓰지 않는다)'} / 범위: {scope}")

    conn = get_db_connection()
    try:
        candidates = fetch_candidates(conn, args.trip_id)
        if not candidates:
            print("복구할 후보가 없다(UPLOADED, processed_at NULL, final_key 있음 — 0건).")
            return 0

        if not verify_link_prefix(conn, endpoint, bucket):
            return 1

        matched, mismatched, scanned = scan_success_messages(
            get_redis_client(), {row["media_file_id"]: row["final_key"] for row in candidates}
        )
        s3 = get_s3_client()
        plan, skipped, message_ok, s3_ok = build_plan(
            candidates, matched, mismatched, lambda key: check_object(s3, bucket, key), endpoint, bucket
        )
        print_report(candidates, scanned, message_ok, s3_ok, plan, skipped)

        if args.expect is not None and len(plan) != args.expect:
            print(f"중단: 갱신 예정 {len(plan)}건이 --expect {args.expect}건과 다르다. 아무것도 쓰지 않았다.")
            return 1
        if not args.apply:
            print("dry-run이라 아무것도 쓰지 않았다. 반영하려면 --apply를 붙여 다시 실행한다.")
            return 0
        if not plan:
            print("갱신할 행이 없다.")
            return 0

        result = apply_plan(conn, plan)
        if result == 0:
            remaining = count_uploaded(conn, args.trip_id, stuck_only=True)
            print(f"남은 후보(UPLOADED, processed_at NULL, final_key 있음, {scope}): {remaining}건")
            print(f"전체 UPLOADED 행: {count_uploaded(conn)}건")
        return result
    finally:
        conn.close()


if __name__ == "__main__":
    sys.exit(main())
