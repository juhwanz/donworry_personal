"""Save Prometheus samples during an already measured k6 payment run."""

import argparse
import json
import math
from datetime import datetime
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import ProxyHandler, build_opener

SCRAPER = build_opener(ProxyHandler({}))
QUERIES = {
    "pool_active": 'sum(hikaricp_connections_active{job="donworry"})',
    "pool_max": 'sum(hikaricp_connections_max{job="donworry"})',
    "pool_pending": 'sum(hikaricp_connections_pending{job="donworry"})',
    "pool_timeout_total": 'sum(hikaricp_connections_timeout_total{job="donworry"})',
    "pool_acquire_p95_ms": (
        "1000 * histogram_quantile(0.95, sum by (le) (rate("
        'hikaricp_connections_acquire_seconds_bucket{job="donworry"}[15s])))'
    ),
    "process_cpu_percent": '100 * max(process_cpu_usage{job="donworry"})',
    "system_cpu_percent": '100 * max(system_cpu_usage{job="donworry"})',
    "heap_mib": 'sum(jvm_memory_used_bytes{job="donworry",area="heap"}) / 1048576',
    "gc_pause_seconds_total": 'sum(jvm_gc_pause_seconds_sum{job="donworry"})',
    "payment_capture_count": 'sum(donworry_payment_capture_duration_seconds_count{job="donworry"})',
}


def bounds(path):
    stages = {}
    with path.open() as file:
        for line in file:
            sample = json.loads(line)
            if sample.get("type") != "Point" or sample.get("metric") not in (
                "payment_post_started",
                "payment_post_responses",
            ):
                continue
            point = sample["data"]
            name = point["tags"]["scenario"]
            timestamp = datetime.fromisoformat(point["time"]).timestamp()
            stage = stages.setdefault(name, {"start": timestamp, "end": timestamp})
            stage["start"] = min(stage["start"], timestamp)
            stage["end"] = max(stage["end"], timestamp)
    if not stages:
        raise ValueError("k6 결제 표본이 없습니다.")
    return stages


def query_range(expression, start, end):
    url = "http://127.0.0.1:19090/api/v1/query_range?" + urlencode(
        {"query": expression, "start": start, "end": end, "step": "5s"}
    )
    with SCRAPER.open(url, timeout=15) as response:
        payload = json.load(response)
    if payload["status"] != "success" or payload["data"]["resultType"] != "matrix":
        raise ValueError("Prometheus 구간 조회 실패")
    rows = payload["data"]["result"]
    if len(rows) > 1:
        raise ValueError("집계 지표에 여러 시계열이 반환되었습니다.")
    return [
        [timestamp, number]
        for row in rows
        for timestamp, value in row["values"]
        if math.isfinite(number := float(value))
    ]


def summary(samples, start, end):
    values = [value for timestamp, value in samples if start <= timestamp <= end]
    if not values:
        return {"samples": 0}
    return {
        "samples": len(values),
        "min": round(min(values), 6),
        "max": round(max(values), 6),
        "mean": round(sum(values) / len(values), 6),
        "first": round(values[0], 6),
        "last": round(values[-1], 6),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path)
    args = parser.parse_args()
    stages = bounds(args.results / "k6.jsonl")
    first = min(s["start"] for s in stages.values())
    last = max(s["end"] for s in stages.values())
    series = {
        name: query_range(
            query, math.floor(first / 5) * 5 - 15, math.ceil(last / 5) * 5 + 10
        )
        for name, query in QUERIES.items()
    }
    report = {
        "step_seconds": 5,
        "acquire_p95_window_seconds": 15,
        "queries": QUERIES,
        "stages": {
            name: {
                **stage,
                "metrics": {
                    metric: summary(samples, stage["start"], stage["end"])
                    for metric, samples in series.items()
                },
            }
            for name, stage in stages.items()
        },
        "series": series,
    }
    path = args.results / "monitoring.json"
    path.write_text(json.dumps(report, indent=2) + "\n")
    print(f"모니터링 결과: {path}")


if __name__ == "__main__":
    main()
