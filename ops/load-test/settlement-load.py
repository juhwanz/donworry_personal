"""Prepare real captured payments in an isolated settlement load-test database."""

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import uuid4

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(REPO / "scripts/demo/merchant"))
from merchant_connect import confirm_capture, send

ORIGIN = "http://127.0.0.1:18082"
MERCHANT = "CAKESHOP"
PROJECT = os.environ.get("COMPOSE_PROJECT_NAME", "")
COMPOSE = [
    "docker",
    "compose",
    "-p",
    PROJECT,
    "-f",
    str(HERE / "compose.yml"),
    "-f",
    str(HERE / "compose.monitoring.yml"),
    "-f",
    str(HERE / "compose.settlement.yml"),
]


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def compose(*args, input_text=None):
    return subprocess.run(
        [*COMPOSE, *args],
        cwd=REPO,
        input=input_text or "",
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    ).stdout.strip()


def sql(query):
    result = compose(
        "exec",
        "-T",
        "mariadb",
        "sh",
        "-c",
        'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb --batch --skip-column-names '
        '-u "$MARIADB_USER" "$MARIADB_DATABASE"',
        input_text=query,
    )
    return [line.split("\t") for line in result.splitlines()]


def check_environment():
    check(
        re.fullmatch(r"donworry-load-settlement(?:-[a-z0-9]+)?", PROJECT),
        "COMPOSE_PROJECT_NAME은 donworry-load-settlement 계열 시험 프로젝트여야 합니다.",
    )
    check(
        compose("port", "backend", "8081") == "127.0.0.1:18082",
        "시험 백엔드의 루프백 포트를 확인하세요.",
    )
    for flag in (
        "DONWORRY_SCHEDULING_ENABLED",
        "SETTLEMENT_COMPLETION_ENABLED",
        "SETTLEMENT_REFUND_RECEIVING_ENABLED",
        "PAYMENT_REFUND_COMPLETION_ENABLED",
    ):
        check(
            compose("exec", "-T", "backend", "printenv", flag) == "true",
            f"{flag} 활성화 필요",
        )
    check(
        compose("exec", "-T", "backend", "printenv", "SETTLEMENT_COMPLETION_CRON")
        == "*/5 * * * * *",
        "시험 배치 cron은 5초 주기여야 합니다.",
    )
    check(
        sql("SELECT DATABASE()") == [["donworry_load_test"]], "전용 시험 DB가 아닙니다."
    )


def api(method, path, data=None, attempt=""):
    secret = base64.b64decode(
        os.environ["DONWORRY_MERCHANT_HMAC_CAKESHOP"], validate=True
    )
    check(len(secret) >= 32, "시험용 서명 키가 너무 짧습니다.")
    body = json.dumps(data, separators=(",", ":")).encode() if data else b""
    return send(ORIGIN, MERCHANT, secret, method, path, body, attempt, timeout=15)


def seed_payment(run_id, index):
    order = f"SETTLE-{run_id}-{index}"
    secret = base64.b64decode(
        os.environ["DONWORRY_MERCHANT_HMAC_CAKESHOP"], validate=True
    )
    status, result = api(
        "POST",
        "/api/payments",
        {
            "orderRef": order,
            "customerRef": str(10**12 + uuid4().int % 10**12),
            "amount": 1000,
            "orderCreatedAt": (datetime.now(UTC) - timedelta(seconds=1)).isoformat(),
        },
        str(uuid4()),
    )
    check(
        status in (200, 202) and isinstance(result.get("paymentId"), int),
        f"{order} 접수 실패 HTTP {status}",
    )
    payment_id = result["paymentId"]
    check(
        confirm_capture(
            ORIGIN, MERCHANT, secret, payment_id, status, result["paymentStatus"]
        ),
        f"{order} 매입 완료 확인 실패",
    )
    return payment_id


def ids_sql(ids):
    check(
        ids and all(type(value) is int and value > 0 for value in ids),
        "유효한 시험 결제 ID가 필요합니다.",
    )
    return ",".join(str(value) for value in ids)


def fixtures(path):
    data = json.loads(path.read_text())
    check(
        data["project"] == PROJECT and re.fullmatch(r"[a-f0-9]{32}", data["run_id"]),
        "다른 시험 프로젝트의 결과 파일입니다.",
    )
    ids = ids_sql(data["payment_ids"])
    # 시험 실행에서 생성한 주문만 대상으로 삼는다.
    check(
        sql(f"""
        SELECT COUNT(*) FROM payments p JOIN merchants m ON m.merchant_id=p.merchant_id
        WHERE m.merchant_code='CAKESHOP' AND p.order_ref LIKE 'SETTLE-{data["run_id"]}-%'
          AND p.payment_id IN ({ids})
    """)
        == [[str(len(data["payment_ids"]))]],
        "시험 거래와 실행 ID가 일치하지 않습니다.",
    )
    return data


def seed(args):
    check(args.count > 0, "준비 건수는 양수여야 합니다.")
    check(
        sql("SELECT COUNT(*) FROM payments; SELECT COUNT(*) FROM merchant_payouts;")
        == [["0"], ["0"]],
        "결제와 지급 원장이 없는 새 시험 DB가 필요합니다.",
    )
    args.output.mkdir(parents=True)
    run_id = uuid4().hex
    print(f"시험 결제 {args.count}건 준비 중…", flush=True)
    with (
        (args.output / "seed.log").open("w") as log,
        redirect_stdout(log),
        ThreadPoolExecutor(max_workers=4) as pool,
    ):
        ids = list(
            pool.map(lambda index: seed_payment(run_id, index), range(args.count))
        )
    data = {"project": PROJECT, "run_id": run_id, "payment_ids": ids}
    file = args.output / "fixtures.json"
    file.write_text(json.dumps(data, indent=2) + "\n")
    check(
        sql(f"""
        SELECT COUNT(*) FROM settlements WHERE payment_id IN ({ids_sql(ids)})
        AND status='SCHEDULED' AND gross_amount=1000 AND card_fee_amount=20
        AND pg_fee_amount=20 AND settlement_amount=960
    """)
        == [[str(args.count)]],
        "정산 예정금 또는 수수료 불일치",
    )
    print(f"시험 결제와 정산 예정금 검증: {file}")


def mature(args):
    data = fixtures(args.file)
    check(args.after >= 1, "정산 대상 시각은 1초 이상 뒤로 설정하세요.")
    check("due_at" not in data, "이미 만기를 설정한 시험 실행입니다.")
    ids = ids_sql(data["payment_ids"])
    check(
        sql("SELECT COUNT(*) FROM merchant_payouts") == [["0"]],
        "이미 지급 원장이 있습니다. 새 시험 DB에서 실행하세요.",
    )
    check(
        sql(
            f"SELECT COUNT(*) FROM settlements WHERE payment_id IN ({ids}) AND status='SCHEDULED'"
        )
        == [[str(len(data["payment_ids"]))]],
        "모든 시험 정산이 예정 상태여야 합니다.",
    )
    # 실제 D+3를 기다리지 않고, 시험용 거래의 지급일만 앞당긴다.
    due_epoch = int(time.time()) + args.after
    due = datetime.fromtimestamp((due_epoch // 5 + 1) * 5, UTC)
    changed = sql(f"""
        UPDATE settlements SET scheduled_at='{due:%Y-%m-%d %H:%M:%S}'
        WHERE payment_id IN ({ids}) AND status='SCHEDULED';
        SELECT ROW_COUNT();
    """)
    check(changed == [[str(len(data["payment_ids"]))]], "정산 만기 대상 건수 불일치")
    data["due_at"] = due.replace(microsecond=0).isoformat()
    args.file.write_text(json.dumps(data, indent=2) + "\n")
    print(f"{len(data['payment_ids'])}건의 시험 지급 만기 UTC {data['due_at']}")


def refund_one(payment_id):
    started = datetime.now(UTC)
    then = time.monotonic()
    try:
        status, data = api(
            "POST",
            f"/api/payments/{payment_id}/cancellations",
            {"reason": "정산 혼합 부하 시험"},
            str(uuid4()),
        )
        return {
            "payment_id": payment_id,
            "started_at": started.isoformat(),
            "duration_ms": round((time.monotonic() - then) * 1000, 2),
            "http_status": status,
            "request_status": data.get("requestStatus"),
            "code": data.get("code"),
        }
    except OSError as error:
        return {
            "payment_id": payment_id,
            "started_at": started.isoformat(),
            "duration_ms": round((time.monotonic() - then) * 1000, 2),
            "transport_error": type(error).__name__,
        }


def refund(args):
    data = fixtures(args.file)
    check(0 < args.count <= len(data["payment_ids"]), "환불 대상 건수를 확인하세요.")
    check(
        "refund_payment_ids" not in data,
        "환불 요청 기록이 있습니다. 새 시험 실행을 준비하세요.",
    )
    check(0 <= args.before_count < args.count, "만기 전 환불 건수를 확인하세요.")
    check(
        not args.before_count or args.at_due, "만기 전 환불에는 --at-due가 필요합니다."
    )
    due = None
    if args.at_due:
        due = datetime.fromisoformat(data["due_at"])
        lead = 10 if args.before_count else 0
        check(
            (due - datetime.now(UTC)).total_seconds() > lead,
            "환불 시작 시각이 지났습니다.",
        )
    data["refund_payment_ids"] = data["payment_ids"][: args.count]
    args.file.write_text(json.dumps(data, indent=2) + "\n")
    output = args.file.parent / "refunds.json"
    groups = [(due, data["refund_payment_ids"])]
    if args.before_count:
        groups = [
            (
                due - timedelta(seconds=10),
                data["refund_payment_ids"][: args.before_count],
            ),
            (due, data["refund_payment_ids"][args.before_count :]),
        ]
    results = []
    with ThreadPoolExecutor(max_workers=4) as pool:
        for start, ids in groups:
            if start is not None:
                wait = max(0, (start - datetime.now(UTC)).total_seconds())
                print(f"환불 {len(ids)}건 시작까지 {wait:.1f}초 대기", flush=True)
                time.sleep(wait)
            results.extend(pool.map(refund_one, ids))
            output.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n")
    print(f"환불 요청 결과: {output}")
    check(
        all(r.get("http_status") in (200, 202) for r in results),
        "예상 밖 환불 응답이 있습니다.",
    )


def verify(args):
    data = fixtures(args.file)
    ids = ids_sql(data["payment_ids"])
    rows = sql(f"""
        SELECT p.payment_id,p.amount,c.capture_amount,s.gross_amount,s.card_fee_amount,
               s.pg_fee_amount,s.settlement_amount,s.status,
               COALESCE(pc.status,'NONE'),COALESCE(a.status,'NONE'),COALESCE(a.disposition,'NONE'),
               COALESCE(a.adjustment_amount,0),COALESCE(a.remaining_amount,0),
               COALESCE(i.settlement_amount,0),COALESCE(i.payout_id,0),
               COALESCE(a.refund_amount,0),COALESCE(a.card_fee_return,0),COALESCE(a.pg_fee_return,0),
               p.status, c.status, COALESCE(pc.operation,'NONE'), COALESCE(pc.amount,0)
        FROM payments p LEFT JOIN captures c ON c.payment_id=p.payment_id
        LEFT JOIN settlements s ON s.payment_id=p.payment_id
        LEFT JOIN payment_cancellations pc ON pc.payment_id=p.payment_id
        LEFT JOIN settlement_refund_adjustments a ON a.payment_id=p.payment_id
        LEFT JOIN merchant_payout_items i ON i.settlement_id=s.settlement_id
        WHERE p.payment_id IN ({ids}) ORDER BY p.payment_id
    """)
    refunds_path = args.file.parent / "refunds.json"
    expected_refunds = set(data.get("refund_payment_ids", []))
    attempted_refunds = (
        json.loads(refunds_path.read_text()) if refunds_path.exists() else []
    )
    errors = []
    if (
        not expected_refunds.issubset(data["payment_ids"])
        or expected_refunds != {r["payment_id"] for r in attempted_refunds}
        or len(expected_refunds) != len(attempted_refunds)
    ):
        errors.append("환불 요청 결과 누락")
    if any(r.get("http_status") not in (200, 202) for r in attempted_refunds):
        errors.append("예상 밖 환불 HTTP 응답")
    counts = {"scheduled": 0, "completed": 0, "unpaid_exclusion": 0, "recovery": 0}
    paid = 0
    for row in rows:
        payment_id = int(row[0])
        if row[1:7] != ["1000", "1000", "1000", "20", "20", "960"]:
            errors.append(f"{payment_id}: 결제·매입·수수료·정산 금액 불일치")
        if row[18:20] != ["CAPTURED", "COMPLETED"]:
            errors.append(f"{payment_id}: 원 결제·매입 상태 불일치")
        state, cancellation, adjustment, disposition = row[7:11]
        adjusted, remaining, item, payout = row[11:15]
        if payment_id in expected_refunds:
            if (
                cancellation != "SUCCEEDED"
                or adjustment != "APPLIED"
                or adjusted != "960"
                or row[15:18] != ["1000", "20", "20"]
                or row[20:22] != ["REFUND", "1000"]
            ):
                errors.append(f"{payment_id}: 환불 또는 조정 미완료/불일치")
            if (
                disposition == "UNPAID_EXCLUSION"
                and state == "CANCELED"
                and remaining == item == payout == "0"
            ):
                counts["unpaid_exclusion"] += 1
            elif (
                disposition == "RECOVERY"
                and state == "COMPLETED"
                and remaining == item == "960"
                and int(payout) > 0
            ):
                counts["recovery"] += 1
                paid += 960
            else:
                errors.append(f"{payment_id}: 환불 분류·지급·회수 잔액 불일치")
        elif (
            cancellation == adjustment == "NONE"
            and state == "COMPLETED"
            and item == "960"
            and int(payout) > 0
        ):
            counts["completed"] += 1
            paid += 960
        elif cancellation == adjustment == "NONE" and state == "SCHEDULED":
            counts["scheduled"] += 1
        else:
            errors.append(
                f"{payment_id}: 예상 밖 정산 상태 {state}/{cancellation}/{adjustment}"
            )
    if len(rows) != len(data["payment_ids"]) or len({r[0] for r in rows}) != len(rows):
        errors.append("거래 누락 또는 중복")
    payouts = sql(
        "SELECT settlement_total,refund_deduction_total,payout_amount,completed_at FROM merchant_payouts WHERE status='COMPLETED'"
    )
    if [row[:3] for row in payouts] != ([[str(paid), "0", str(paid)]] if paid else []):
        errors.append("일일 지급 원장 합계 불일치")
    if "due_at" in data and counts["scheduled"]:
        errors.append("만기 정산 미완료")
    if "due_at" not in data and (
        counts["scheduled"] != len(data["payment_ids"]) - len(expected_refunds)
        or counts["unpaid_exclusion"] != len(expected_refunds)
    ):
        errors.append("만기 미설정 시험 거래의 예정·환불 제외 상태 불일치")
    report = {
        "checked_at": datetime.now(UTC).isoformat(),
        "seed_count": len(rows),
        "refund_count": len(expected_refunds),
        **counts,
        "payout_amount": paid,
        "remaining_refund_amount": counts["recovery"] * 960,
        "due_at": data.get("due_at"),
        "payout_completed_at_utc": payouts[0][3] if payouts else None,
        "errors": errors,
    }
    (args.file.parent / "settlement-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    check(not errors, "정산 대조 실패 또는 처리 중")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("seed")
    prepare.add_argument("output", type=Path)
    prepare.add_argument("--count", type=int, default=200)
    prepare.set_defaults(action=seed)
    for name, action in (("mature", mature), ("refund", refund), ("verify", verify)):
        command = commands.add_parser(name)
        command.add_argument("file", type=Path)
        command.set_defaults(action=action)
        if name == "mature":
            command.add_argument("--after", type=int, default=90)
        if name == "refund":
            command.add_argument("--count", type=int, default=20)
            command.add_argument("--at-due", action="store_true")
            command.add_argument(
                "--before-count",
                type=int,
                default=0,
                help="만기 10초 전에 먼저 요청할 건수",
            )
    args = parser.parse_args()
    check_environment()
    args.action(args)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f"시험 Compose 명령 실패 (종료 코드 {error.returncode})")
    except (
        OSError,
        ValueError,
        RuntimeError,
        KeyError,
        subprocess.TimeoutExpired,
    ) as error:
        sys.exit(str(error))
