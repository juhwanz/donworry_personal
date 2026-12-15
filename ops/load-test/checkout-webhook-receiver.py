"""Receive and reconcile signed checkout webhooks on the local test machine."""

import base64
import binascii
import hashlib
import hmac
import json
import os
import re
import sys
import threading
import time
from collections import Counter
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import URLError

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts/demo/merchant"))
from merchant_connect import send

ORIGIN = "http://127.0.0.1:18082"
MERCHANT = "CAKESHOP"
PORT = 18083
EVENT_ID = re.compile(r"evt_([1-9][0-9]*)_[A-Z_]+_[AN]")


class Receiver(BaseHTTPRequestHandler):
    def log_message(self, _format, *args):
        pass

    def reply(self, status, value=None):
        body = json.dumps(value).encode() if value is not None else b""
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/results":
            self.reply(404)
            return
        with self.server.lock:
            results = {
                "attempts": dict(self.server.attempts),
                "signedLookups": self.server.lookups,
                "orders": dict(self.server.orders),
                "deliveries": {order: dict(events) for order, events in self.server.deliveries.items()},
            }
        self.reply(200, results)

    def do_POST(self):
        mode = self.path
        if mode not in {"/webhook", "/retry-once", "/always-fail"}:
            self.reply(404)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            timestamp = self.headers.get("X-Timestamp", "")
            current = abs(int(time.time()) - int(timestamp)) <= 300
        except ValueError:
            self.reply(400)
            return
        if not 0 < length <= 16384:
            self.reply(400)
            return
        raw = self.rfile.read(length)
        event = self.headers.get("X-Event-Id", "")
        event_match = EVENT_ID.fullmatch(event)
        signature = self.headers.get("X-Signature", "")
        if not current or not event_match or self.headers.get("X-Merchant-Code") != MERCHANT:
            self.reply(401)
            return
        canonical = "\n".join([
            "DONWORRY-WEBHOOK-V1", MERCHANT, timestamp, event, hashlib.sha256(raw).hexdigest(),
        ])
        expected = hmac.new(self.server.key, canonical.encode(), hashlib.sha256).hexdigest()
        if not re.fullmatch(r"[a-f0-9]{64}", signature) or not hmac.compare_digest(expected, signature):
            self.reply(401)
            return
        try:
            payload = json.loads(raw)
        except (ValueError, UnicodeError):
            self.reply(400)
            return
        payment_id = int(event_match[1])
        if not isinstance(payload, dict) or payload.get("eventId") != event or payload.get("paymentId") != payment_id:
            self.reply(400)
            return
        order_ref = payload.get("orderRef")
        if not isinstance(order_ref, str) or not order_ref:
            self.reply(400)
            return

        with self.server.lock:
            self.server.attempts[event] += 1
            reject_first = False
            if mode == "/retry-once":
                events = self.server.deliveries.setdefault(order_ref, {})
                reject_first = event not in events
                events.setdefault(event, "rejected")
        if mode == "/always-fail" or reject_first:
            self.reply(503)
            return

        with self.server.lock:
            self.server.lookups += 1
        try:
            status, payment = send(ORIGIN, MERCHANT, self.server.key, "GET", f"/api/payments/{payment_id}", timeout=2)
        except (URLError, TimeoutError):
            self.reply(502)
            return
        if status != 200 or payment.get("paymentId") != payment_id or payment.get("orderRef") != order_ref:
            self.reply(502)
            return

        changed_at = datetime.fromisoformat(payment["statusChangedAt"])
        with self.server.lock:
            previous = self.server.orders.get(order_ref)
            if previous is None or changed_at >= datetime.fromisoformat(previous["statusChangedAt"]):
                self.server.orders[order_ref] = payment
            self.server.deliveries.setdefault(order_ref, {})[event] = (
                "retried" if mode == "/retry-once" else "received"
            )
        self.reply(204)


def main():
    try:
        key = base64.b64decode(os.environ.get("DONWORRY_MERCHANT_HMAC_CAKESHOP", ""), validate=True)
    except (ValueError, binascii.Error):
        key = b""
    if len(key) < 32:
        raise SystemExit("DONWORRY_MERCHANT_HMAC_CAKESHOP에 시험용 Base64 키를 설정하세요.")
    with ThreadingHTTPServer(("127.0.0.1", PORT), Receiver) as server:
        server.key = key
        server.lock = threading.Lock()
        server.attempts = Counter()
        server.lookups = 0
        server.orders = {}
        server.deliveries = {}
        print(f"테스트 수신기 http://127.0.0.1:{PORT}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
