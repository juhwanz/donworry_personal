#!/usr/bin/env python3
"""로컬 결제 부하를 실행하고 k6 표본과 전용 MariaDB의 거래 결과를 대조한다."""

import argparse
import hashlib
import json
import os
import platform
import subprocess
import sys
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import ProxyHandler, build_opener
from uuid import uuid4

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
RATES = {"warmup": 1, "rate_1": 1, "rate_5": 5, "rate_10": 10}
SCRAPER = build_opener(ProxyHandler({}))


def read_command(*command):
    return subprocess.check_output(command, text=True).strip()


def percentiles(samples):
    if not samples:
        return None
    ordered = sorted(samples)
    result = {}
    for label, fraction in (("p50", 0.50), ("p95", 0.95), ("p99", 0.99)):
        index = (len(ordered) - 1) * fraction
        lower = int(index)
        upper = min(lower + 1, len(ordered) - 1)
        result[label] = round(
            ordered[lower] + (ordered[upper] - ordered[lower]) * (index - lower), 3
        )
    return result


def compose_sql(query):
    return subprocess.run(
        [
            "docker",
            "compose",
            "-f",
            str(HERE / "compose.yml"),
            "-f",
            str(HERE / "compose.monitoring.yml"),
            "exec",
            "-T",
            "mariadb",
            "sh",
            "-c",
            'MYSQL_PWD="$MARIADB_PASSWORD" exec mariadb --batch --skip-column-names '
            '-u "$MARIADB_USER" "$MARIADB_DATABASE"',
        ],
        input=query,
        capture_output=True,
        text=True,
        check=True,
        timeout=10,
        cwd=REPO,
    ).stdout.splitlines()


def app_metric(metric):
    query = f'sum({metric}{{job="donworry"}})'
    url = "http://127.0.0.1:19090/api/v1/query?" + urlencode({"query": query})
    with SCRAPER.open(url, timeout=5) as response:
        rows = json.load(response)["data"]["result"]
    return float(rows[0]["value"][1]) if rows else 0.0


def sample_idle(smoke):
    if app_metric("up") != 1:
        raise ValueError("Prometheus에서 donworry 타깃이 UP인지 확인하세요.")
    metric = "hikaricp_connections_acquire_seconds_count"
    before = app_metric(metric)
    seconds = 0 if smoke else 15
    if seconds:
        time.sleep(seconds)
    after = app_metric(metric)
    enabled = read_command(
        "docker",
        "compose",
        "-f",
        str(HERE / "compose.yml"),
        "-f",
        str(HERE / "compose.monitoring.yml"),
        "exec",
        "-T",
        "backend",
        "printenv",
        "DONWORRY_SCHEDULING_ENABLED",
    )
    return {
        "observation_seconds": seconds,
        "spring_scheduling_enabled": enabled,
        "pool_acquisitions": after - before,
    }


def capture_timer():
    count = app_metric("donworry_payment_capture_duration_seconds_count")
    seconds = app_metric("donworry_payment_capture_duration_seconds_sum")
    return int(count), seconds


def read_samples(path, smoke):
    duration = {"warmup": 2 if smoke else 60}
    duration.update(
        {stage: 3 if smoke else 300 for stage in RATES if stage != "warmup"}
    )
    stages = {}
    for stage, rate in RATES.items():
        stages[stage] = {
            "target_rps": rate,
            "duration_seconds": duration[stage],
            "posts_started": 0,
            "dropped_iterations": 0,
            "http_statuses": Counter(),
            "http_durations": [],
        }

    last_post = None
    with path.open() as samples:
        for line in samples:
            sample = json.loads(line)
            if sample["type"] != "Point":
                continue
            point = sample["data"]
            tags = point.get("tags", {})
            stage = stages.get(tags.get("scenario"))
            if stage is None:
                continue
            value = point["value"]
            match sample["metric"]:
                case "payment_post_started":
                    stage["posts_started"] += int(value)
                case "payment_post_responses":
                    stage["http_statuses"][tags["status"]] += int(value)
                    finished = datetime.fromisoformat(
                        point["time"].replace("Z", "+00:00")
                    )
                    last_post = (
                        finished if last_post is None else max(last_post, finished)
                    )
                case "dropped_iterations":
                    stage["dropped_iterations"] += int(value)
                case "http_req_duration":
                    stage["http_durations"].append(value)

    for stage in stages.values():
        sent = stage["posts_started"]
        statuses = stage["http_statuses"]
        accepted = statuses["200"] + statuses["202"]
        stage["actual_rps"] = round(sent / stage["duration_seconds"], 3)
        stage["http_error_rate"] = round((sent - accepted) / sent, 6) if sent else None
        samples = stage.pop("http_durations")
        stage["http_samples"] = len(samples)
        stage["http_ms"] = percentiles(samples)
    return stages, last_post


def payment_query(run_id):
    # 실행 ID는 uuid4().hex에서만 만들어져 SQL에 들어가는 문자는 0-9a-f로 제한된다.
    return f"""
SELECT p.order_ref, p.status, COALESCE(f.result, 'NONE'),
       IF(c.status = 'COMPLETED', 1, 0), IF(s.status = 'SCHEDULED', 1, 0),
       CASE WHEN p.status = 'CAPTURED'
            THEN TIMESTAMPDIFF(MICROSECOND, p.created_at, p.status_changed_at) END
FROM merchants m
JOIN payments p ON p.merchant_id = m.merchant_id
LEFT JOIN fds_evaluations f ON f.evaluation_id = (
    SELECT first_eval.evaluation_id FROM fds_evaluations first_eval
    WHERE first_eval.merchant_id = p.merchant_id
      AND first_eval.customer_ref = p.customer_ref
      AND first_eval.payment_id = p.payment_id
    ORDER BY first_eval.evaluation_id LIMIT 1
)
LEFT JOIN captures c ON c.payment_id = p.payment_id
LEFT JOIN settlements s ON s.payment_id = p.payment_id AND s.capture_id = c.capture_id
WHERE m.merchant_code = 'CAKESHOP' AND p.order_ref LIKE 'K6-{run_id}-%'
"""


def payment_totals(run_id, stages):
    db = {
        name: {
            "orders": Counter(),
            "payment_statuses": Counter(),
            "fds_results": Counter(),
            "completed_captures": 0,
            "scheduled_settlements": 0,
            "capture_times": [],
        }
        for name in stages
    }
    for row in compose_sql(payment_query(run_id)):
        order, status, fds, captured, settled, micros = row.split("\t")
        stage = db[order.split("-")[2]]
        stage["orders"][order] += 1
        stage["payment_statuses"][status] += 1
        stage["fds_results"][fds] += 1
        stage["completed_captures"] += int(captured)
        stage["scheduled_settlements"] += int(settled)
        if micros != "NULL":
            stage["capture_times"].append(int(micros) / 1000)

    for name, stage in db.items():
        orders = stage.pop("orders")
        capture_times = stage.pop("capture_times")
        stage["stored_orders"] = len(orders)
        stage["duplicate_payments"] = orders.total() - len(orders)
        stage["missing_orders"] = max(stages[name]["posts_started"] - len(orders), 0)
        stage["unexpected_orders"] = max(len(orders) - stages[name]["posts_started"], 0)
        stage["unfinished_payments"] = (
            stage["payment_statuses"]["PENDING"] + stage["payment_statuses"]["HELD"]
        )
        stage["capture_state_samples"] = len(capture_times)
        stage["capture_state_ms"] = percentiles(capture_times)
    return db


def observe_payments(run_id, stages, last_post):
    started = last_post or datetime.now(timezone.utc)
    while True:
        totals = payment_totals(run_id, stages)
        unfinished = sum(stage["unfinished_payments"] for stage in totals.values())
        missing = sum(stage["missing_orders"] for stage in totals.values())
        observed = (datetime.now(timezone.utc) - started).total_seconds()
        if unfinished == missing == 0 or observed >= 120:
            return totals, {
                "observed_seconds": round(observed, 3),
                "recovered": unfinished == missing == 0,
                "unfinished_payments": unfinished,
                "missing_orders": missing,
            }
        time.sleep(min(2, 120 - observed))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="이 실행의 결과를 저장할 새 디렉터리")
    parser.add_argument(
        "--smoke", action="store_true", help="단계당 3초만 계약과 집계 확인"
    )
    args = parser.parse_args()

    args.output.mkdir(parents=True)
    samples_path = args.output.resolve() / "k6.jsonl"
    run_id = uuid4().hex
    metadata = {
        "run_id": run_id,
        "mode": "smoke" if args.smoke else "baseline",
        "commit": read_command("git", "-C", str(REPO), "rev-parse", "HEAD"),
        "k6_version": read_command("k6", "version"),
        "host": platform.platform(),
        "docker_cpu_memory": read_command(
            "docker", "info", "--format", "{{.NCPU}} CPU / {{.MemTotal}} bytes"
        ),
        "script_sha256": hashlib.sha256(
            (HERE / "payment-baseline.js").read_bytes()
        ).hexdigest(),
        "runner_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "initial_payments": int(compose_sql("SELECT COUNT(*) FROM payments")[0]),
        "idle": sample_idle(args.smoke),
    }
    captures_before, seconds_before = capture_timer()
    env = {
        name: value for name, value in os.environ.items() if not name.startswith("K6_")
    }
    env.update(
        DONWORRY_LOAD_TEST_RUN_ID=run_id, DONWORRY_LOAD_TEST_MODE=metadata["mode"]
    )
    result = subprocess.run(
        [
            "k6",
            "run",
            "--quiet",
            "--out",
            f"json={samples_path}",
            str(HERE / "payment-baseline.js"),
        ],
        cwd=REPO,
        env=env,
        check=False,
    )
    if not samples_path.exists():
        return result.returncode or 1
    stages, last_post = read_samples(samples_path, args.smoke)
    payments, recovery = observe_payments(run_id, stages, last_post)
    # Prometheus는 5초마다 수집하므로 마지막 DB 대조 뒤에도 새 표본을 기다린다.
    time.sleep(6)
    captures_after, seconds_after = capture_timer()
    timer_count = captures_after - captures_before
    report = {
        **metadata,
        "k6_exit_code": result.returncode,
        "recovery": recovery,
        "http": stages,
        "payments": payments,
        "capture_commit_timer": {
            "count": timer_count,
            "mean_ms": round((seconds_after - seconds_before) * 1000 / timer_count, 3)
            if timer_count > 0
            else None,
        },
    }
    report_path = args.output / "report.json"
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(f"결제 부하 측정 결과: {report_path}")
    normal = all(
        stage["posts_started"] > 0
        and stage["http_error_rate"] == 0
        and payment["payment_statuses"]["CAPTURED"] == stage["posts_started"]
        and payment["fds_results"]["ALLOW"] == stage["posts_started"]
        and payment["completed_captures"]
        == payment["scheduled_settlements"]
        == stage["posts_started"]
        and payment["duplicate_payments"] == payment["unexpected_orders"] == 0
        for name, stage in stages.items()
        for payment in (payments[name],)
    )
    return result.returncode or int(not normal)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except subprocess.CalledProcessError as exc:
        # 실패한 외부 명령의 원문과 환경은 출력하지 않는다.
        sys.exit(
            f"외부 명령 실패 ({exc.returncode}). 시험 Compose와 실행 도구를 확인하세요."
        )
    except (OSError, ValueError, subprocess.TimeoutExpired) as exc:
        sys.exit(str(exc))
