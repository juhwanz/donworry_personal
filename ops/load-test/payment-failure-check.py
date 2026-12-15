"""Exercise issue #22 payment paths against the loopback test backend."""

import argparse
import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import sys
from threading import Barrier
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, build_opener
from uuid import uuid4

DEMO = Path(__file__).resolve().parents[2] / "scripts" / "demo"
sys.path[:0] = [str(DEMO / "merchant"), str(DEMO / "legacy")]
from fds_demo_session import staff_session
from merchant_connect import NoRedirect, send

ORIGIN = "http://127.0.0.1:18082"
RECEIVER = "http://127.0.0.1:18083"
PAYMENTS = "/api/payments"
MERCHANT = "CAKESHOP"
REQUEST_TIMEOUT = 40
RESULT_TIMEOUT = 20


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def encode(data):
    return json.dumps(data, separators=(",", ":")).encode()


def signed(method, target, data=b"", attempt="", *, timeout=REQUEST_TIMEOUT):
    key = base64.b64decode(os.environ["DONWORRY_MERCHANT_HMAC_CAKESHOP"], validate=True)
    check(len(key) >= 32, "시험 가맹점 키가 32바이트 미만입니다.")
    return send(ORIGIN, MERCHANT, key, method, target, data, attempt, timeout=timeout)


def checkout_request(target, body=None, *, timeout=REQUEST_TIMEOUT):
    request = Request(ORIGIN + target, data=encode(body) if body is not None else None)
    if body is not None:
        request.add_header("Content-Type", "application/json")
    try:
        response = build_opener(NoRedirect()).open(request, timeout=timeout)
    except HTTPError as error:
        response = error
    with response:
        try:
            data = json.load(response)
        except ValueError:
            data = {}
        return response.status, data if isinstance(data, dict) else {}


def customer_ref():
    return str(10**12 + uuid4().int % 10**12)


def payment(order, customer=None, amount=1000, **signals):
    return {
        "orderRef": order,
        "customerRef": customer if customer is not None else customer_ref(),
        "amount": amount,
        "orderCreatedAt": (datetime.now(timezone.utc) - timedelta(seconds=1)).isoformat(timespec="milliseconds"),
        **signals,
    }


def concurrent(count, call):
    start = Barrier(count)

    def submit():
        start.wait(timeout=10)
        return call()

    with ThreadPoolExecutor(max_workers=count) as pool:
        futures = [pool.submit(submit) for _ in range(count)]
        results = []
        transport_errors = Counter()
        for future in futures:
            try:
                results.append(future.result())
            except OSError as error:
                transport_errors[type(error).__name__] += 1
    print("동시 요청 HTTP 분포", dict(sorted(Counter(status for status, _ in results).items())))
    check(not transport_errors, f"동시 요청에서 HTTP 응답을 받지 못했습니다. {dict(transport_errors)}")
    return results


def check_duplicate_responses(responses, accepted_statuses):
    for status, data in responses:
        code = data.get("code") or "(코드 없음)"
        check(
            status in accepted_statuses or (status, code) == (503, "PAYMENT_PROCESSING_UNAVAILABLE"),
            f"동시 요청에서 예상 밖 응답 HTTP {status} {code}",
        )


def wait_for_payment_result(read, expected, description):
    deadline = time.monotonic() + RESULT_TIMEOUT
    while (remaining := deadline - time.monotonic()) > 0:
        status, response = read(remaining)
        check(status == 200, f"{description} 조회 실패 HTTP {status} {response.get('code') or '(코드 없음)'}")
        current = response.get("paymentStatus")
        if current == expected:
            if expected == "CAPTURED":
                check(response.get("authorized") is True, f"{description} 매입 결과에 승인 여부가 빠졌습니다.")
            return
        check(current == "PENDING", f"{description}의 예상 상태는 {expected}, 조회 상태는 {current}입니다.")
        time.sleep(max(0, min(0.25, deadline - time.monotonic())))
    raise RuntimeError(f"{description}의 {expected} 상태 대기 시간 초과")


def wait_for_payment(payment_id, expected):
    wait_for_payment_result(
        lambda remaining: signed("GET", f"{PAYMENTS}/{payment_id}", timeout=remaining),
        expected,
        f"결제 {payment_id}",
    )


def signed_duplicates(run):
    order = f"{run}-signed"
    body = payment(order)
    raw = encode(body)
    attempt = str(uuid4())
    responses = concurrent(12, lambda: signed("POST", PAYMENTS, raw, attempt))
    check_duplicate_responses(responses, (200, 202))
    accepted_ids = {data["paymentId"] for status, data in responses if status in (200, 202)}
    check(len(accepted_ids) == 1, f"같은 키로 접수된 결제 ID: {accepted_ids}")
    payment_id = accepted_ids.pop()
    wait_for_payment(payment_id, "CAPTURED")
    status, data = signed("POST", PAYMENTS, raw, attempt)
    check(status == 200 and data.get("paymentId") == payment_id, "매입 후 재요청이 같은 결제를 반환하지 않았습니다.")
    status, data = signed("POST", PAYMENTS, encode({**body, "amount": 2000}), attempt)
    check((status, data.get("code")) == (409, "IDEMPOTENCY_KEY_CONFLICT"), "다른 본문이 충돌로 거절되지 않았습니다.")
    print(f"동일 키 대조 대상 {order} {payment_id}")


def submit_for_interruption(run, request_file):
    body = payment(f"{run}-interrupted")
    attempt = str(uuid4())
    with request_file.open("x", encoding="utf-8") as file:
        json.dump({"body": body, "attempt": attempt}, file)
    print(f"중단 대조 대상 {body['orderRef']}. 요청 본문과 키 저장 위치 {request_file}", flush=True)
    status, data = signed("POST", PAYMENTS, encode(body), attempt)
    check(status in (200, 202), f"최초 결제 제출 실패 HTTP {status} {data.get('code')}")


def retry_interrupted(request_file, payment_id):
    with request_file.open(encoding="utf-8") as file:
        saved = json.load(file)
    target = f"{PAYMENTS}/{payment_id}"
    status, current = signed("GET", target)
    expected_order = saved["body"]["orderRef"]
    check(
        status == 200 and current.get("orderRef") == expected_order
        and current.get("paymentStatus") == "PENDING" and current.get("authorized") is False,
        f"결제 {payment_id}가 재요청 전 미승인 PENDING 시험 주문 {expected_order}와 일치하지 않습니다.",
    )
    status, response = signed("POST", PAYMENTS, encode(saved["body"]), saved["attempt"])
    check(
        status in (200, 202) and response.get("paymentId") == payment_id,
        f"동일 키 재요청에서 기존 결제를 반환하지 않았습니다. HTTP {status} {response.get('code')}",
    )
    wait_for_payment(payment_id, "CAPTURED")
    print(f"중단 결제 재개 대조 대상 {expected_order} {payment_id}")


def create_session(order, notify, **fields):
    status, session = signed(
        "POST", "/api/payment-sessions",
        encode({
            **payment(order, **fields), "orderName": "로컬 시험 주문",
            "successUrl": RECEIVER + "/success", "failUrl": RECEIVER + "/fail",
            "notifyUrl": RECEIVER + "/" + notify,
        }),
        str(uuid4()),
    )
    check(status == 200 and "sessionKey" in session, f"결제 세션 생성 실패 HTTP {status}")
    return "/api/checkout/" + session["sessionKey"]


def checkout_duplicates(run):
    order = f"{run}-checkout"
    target = create_session(order, "webhook")
    status, _ = checkout_request(target)
    check(status == 200, f"결제창 열기 실패 HTTP {status}")
    body = {"card": "A", "deviceId": str(uuid4())}
    responses = concurrent(8, lambda: checkout_request(target + "/payments", body))
    check_duplicate_responses(responses, (200,))
    submitted = [data for status, data in responses if status == 200]
    check(submitted, "동시 결제에서 성공 응답이 없습니다.")
    check(
        all(data.get("paymentStatus") in ("PENDING", "CAPTURED") for data in submitted),
        "동시 결제 응답에 예상과 다른 결제 상태가 있습니다.",
    )
    status, repeated = checkout_request(target + "/payments", body)
    check(
        status == 200 and repeated.get("paymentStatus") in ("PENDING", "CAPTURED"),
        f"결제창 재제출 실패 HTTP {status} {repeated.get('code') or repeated.get('paymentStatus')}",
    )
    wait_for_payment_result(
        lambda remaining: checkout_request(target + "/result", timeout=remaining),
        "CAPTURED",
        f"결제창 주문 {order}",
    )
    status, opened = checkout_request(target)
    check(status == 200 and opened.get("orderRef") == order, f"결제창 새로고침 실패 HTTP {status}")
    status, repeated = checkout_request(target + "/payments", body)
    check(
        status == 200 and repeated.get("paymentStatus") == "CAPTURED" and repeated.get("authorized") is True,
        f"매입 후 결제창 재제출 실패 HTTP {status} {repeated.get('code') or repeated.get('paymentStatus')}",
    )
    print(f"결제창 대조 대상 {order}")


def staff():
    return staff_session(ORIGIN, "staff_test", os.environ["DONWORRY_ISSUE22_STAFF_PASSWORD"])


def error_route(request, scenario):
    query = urlencode({"scenario": scenario})
    return request("POST", "/api/demo/fds-errors/next?" + query, csrf=True)


def fds_error(run, default=False, retry_error=True):
    request = staff()
    scenario = "TRANSIENT_FDS_RULE_DATA_UNAVAILABLE"
    status, data = error_route(request, scenario)
    print("오류 장치 요청", status, data.get("code"))
    if default:
        check(status in (403, 404), "기본 설정에서 오류 장치가 열려 있습니다.")
        return
    check(status == 204, "시연용 FDS 오류 장치를 켜지 못했습니다.")
    order = f"{run}-error"
    status, data = signed("POST", PAYMENTS, encode(payment(order)), str(uuid4()))
    payment_id = data.get("paymentId")
    check(status in (200, 202) and payment_id, "FDS 평가 오류 결제 접수 실패")
    wait_for_payment(payment_id, "PENDING")
    if retry_error:
        status, data = error_route(request, scenario)
        check(status == 204, "재평가 오류 준비 실패")
    target = f"/api/payment-operations/{payment_id}/fds-reevaluations"
    expected = ("MANUAL_REVIEW", "ERROR", "PENDING") if retry_error else ("COMPLETED", "ALLOW", "CAPTURED")
    recovery_status, evaluation, final_payment_status = expected
    status, result = request("POST", target, csrf=True)
    print("재평가", status, result)
    check(
        status == 200 and result.get("paymentId") == payment_id and result.get("recoveryId") is not None
        and result.get("completedAt") and (result.get("status"), result.get("evaluationResult"))
        == (recovery_status, evaluation),
        f"재평가 결과가 {recovery_status}/{evaluation}와 일치하지 않습니다.",
    )
    wait_for_payment(payment_id, final_payment_status)
    status, repeated = request("POST", target, csrf=True)
    print("두 번째 재평가 요청", status, repeated)
    stable_fields = ("paymentId", "recoveryId", "status", "evaluationResult", "completedAt")
    check(
        status == 200 and all(result[field] == repeated.get(field) for field in stable_fields)
        and repeated.get("paymentStatus") == final_payment_status,
        "다시 요청했을 때 기존 재평가 결과와 다릅니다.",
    )
    print(f"FDS ERROR 대조 대상 {order} {payment_id}")


def fds_control(run):
    for case, expected in (("accept", "HELD"), ("void", "HELD"), ("deny", "DENIED")):
        customer = customer_ref()
        for step in range(1, 4 if expected == "HELD" else 3):
            order = f"{run}-{case}-{step}"
            changed = case == "deny" and step == 2
            body = payment(
                order, customer, 600_000,
                cardToken="tok_fixture_new" if changed else "tok_fixture_original",
                deviceId="device-fixture-new" if changed else "device-fixture-original",
            )
            start = time.monotonic()
            status, result = signed("POST", PAYMENTS, encode(body), str(uuid4()))
            payment_id = result.get("paymentId")
            check(status in (200, 202) and payment_id, f"결제 접수 실패: {order}")
            target = expected if step == (3 if expected == "HELD" else 2) else "CAPTURED"
            wait_for_payment(payment_id, target)
            if target == "HELD":
                request = staff()
                deadline = time.monotonic() + 20
                while time.monotonic() < deadline:
                    status, links = request("GET", f"/api/security-cases/payment-links?paymentIds={payment_id}")
                    check(status == 200, "결제 연결 사건 조회 실패")
                    if links:
                        print(f"사건 연결 대조 대상 {order} {payment_id} {links} {time.monotonic() - start:.3f}s")
                        break
                    time.sleep(0.1)
                else:
                    raise RuntimeError(f"{order}: 사건 연결 대기 시간 초과")
            else:
                print(f"FDS 대조 대상 {order} {payment_id} {target}")
        if case == "deny":
            order = f"{run}-deny-checkout"
            url = create_session(order, "webhook", customer=customer, amount=600_000)
            status, result = checkout_request(url + "/payments", {"card": "A", "deviceId": str(uuid4())})
            check(status == 200 and result.get("paymentStatus") == "DENIED", f"결제창 FDS 차단 실패: {status}")
            print(f"결제창 FDS 차단 대조 대상 {order}")


def decide(case_id, decision):
    request = staff()
    url = f"/api/security-cases/{case_id}"
    status, detail = request("GET", url)
    check(status == 200, f"사건 상세 조회 실패 HTTP {status}")
    case = detail["securityCase"]
    payments = detail["payments"]
    check(len(payments) == 1 and payments[0]["paymentStatus"] == "HELD", "보류 결제 한 건인 사건만 판정합니다.")
    report = next(
        (report for report in detail["reports"]
         if report["evidenceVersion"] == case["evidenceVersion"] and report["status"] == "SUCCEEDED"),
        None,
    )
    check(report is not None, "현재 증거 버전의 고정 보고서가 완료되지 않았습니다.")
    status, result = request("POST", url + "/decisions", {
        "evidenceVersion": case["evidenceVersion"],
        "reportId": report["reportId"],
        "decisions": [{"casePaymentId": payments[0]["casePaymentId"], "decision": decision,
                       "reason": "격리된 합성 결제의 재시작 전 기준선 검증"}],
    }, csrf=True)
    check(status == 200, f"직원 판정 실패 HTTP {status} {result.get('code')}")
    print("직원 판정", case_id, decision)


def webhook_retry(run):
    order = f"{run}-retry"
    target = create_session(order, "retry-once")
    status, _ = checkout_request(target + "/payments", {"card": "A", "deviceId": str(uuid4())})
    check(status == 200, f"웹훅 시나리오 결제 제출 실패 HTTP {status}")
    print(f"웹훅 재전송 대조 대상 {order}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=[
        "duplicates", "fds", "default-error-route", "error", "error-recovered",
        "interrupt-submit", "retry", "decision", "webhook",
    ])
    parser.add_argument("--run", default="i22-" + uuid4().hex[:12])
    parser.add_argument("--case-id", type=int)
    parser.add_argument("--decision", choices=["ACCEPT", "REJECT"])
    parser.add_argument("--request-file", type=Path)
    parser.add_argument("--payment-id", type=int)
    args = parser.parse_args()
    if not args.run.isascii() or not args.run.replace("-", "").isalnum():
        parser.error("실행 ID에는 영문·숫자·하이픈만 쓸 수 있습니다.")
    if args.scenario in ("interrupt-submit", "retry") and args.request_file is None:
        parser.error(f"{args.scenario}에는 --request-file이 필요합니다.")
    if args.scenario == "retry" and (args.payment_id is None or args.payment_id <= 0):
        parser.error("retry에는 중단 직후 DB에서 확인한 양의 --payment-id가 필요합니다.")
    if args.scenario == "decision" and (args.case_id is None or args.decision is None):
        parser.error("decision에는 --case-id와 --decision이 필요합니다.")
    print("실행 ID", args.run)
    if args.scenario == "duplicates":
        status, _ = signed("POST", "/api/merchant-connections/check")
        check(status == 204, f"가맹점 연동 확인 실패 HTTP {status}")
        signed_duplicates(args.run)
        checkout_duplicates(args.run)
    elif args.scenario == "fds":
        fds_control(args.run)
    elif args.scenario == "interrupt-submit":
        submit_for_interruption(args.run, args.request_file)
    elif args.scenario == "retry":
        retry_interrupted(args.request_file, args.payment_id)
    elif args.scenario == "decision":
        decide(args.case_id, args.decision)
    elif args.scenario == "webhook":
        webhook_retry(args.run)
    else:
        fds_error(args.run, default=args.scenario == "default-error-route", retry_error=args.scenario != "error-recovered")


if __name__ == "__main__":
    main()
