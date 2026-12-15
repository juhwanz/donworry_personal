"""Regression checks for the local payment verification driver."""

import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "payment_failure_check", Path(__file__).with_name("payment-failure-check.py")
)
driver = importlib.util.module_from_spec(spec)
spec.loader.exec_module(driver)


class DuplicatePaymentChecks(unittest.TestCase):
    def test_concurrent_connection_errors_fail_the_run(self):
        with self.assertRaisesRegex(RuntimeError, "TimeoutError.*2"):
            driver.concurrent(2, self.timeout)

    @staticmethod
    def timeout():
        raise TimeoutError

    def test_temporary_database_error_must_use_the_payment_error_code(self):
        driver.check_duplicate_responses(
            [(202, {"paymentId": 1}), (503, {"code": "PAYMENT_PROCESSING_UNAVAILABLE"})], (200, 202)
        )
        with self.assertRaisesRegex(RuntimeError, "HTTP 503 OTHER_ERROR"):
            driver.check_duplicate_responses([(503, {"code": "OTHER_ERROR"})], (200, 202))

    def test_signed_duplicates_rejects_unexpected_http_error(self):
        responses = [(202, {"paymentId": 1}), (500, {"code": "PAYMENT_INTERNAL_ERROR"})]
        with (
            patch.object(driver, "concurrent", return_value=responses),
            patch.object(driver, "wait_for_payment"),
            patch.object(
                driver, "signed",
                side_effect=[(200, {"paymentId": 1}), (409, {"code": "IDEMPOTENCY_KEY_CONFLICT"})],
            ),
            self.assertRaisesRegex(RuntimeError, "HTTP 500 PAYMENT_INTERNAL_ERROR"),
        ):
            driver.signed_duplicates("example")

    def test_checkout_duplicates_rejects_unexpected_http_error(self):
        responses = [(200, {"paymentStatus": "PENDING"}), (403, {"code": "AUTH_002"})]
        with (
            patch.object(driver, "create_session", return_value="/api/checkout/test"),
            patch.object(driver, "concurrent", return_value=responses),
            patch.object(driver, "checkout_request", side_effect=[
                (200, {}), (200, {"paymentStatus": "PENDING"}),
                (200, {"paymentStatus": "CAPTURED", "authorized": True}),
            ]),
            self.assertRaisesRegex(RuntimeError, "HTTP 403 AUTH_002"),
        ):
            driver.checkout_duplicates("example")

    def test_checkout_duplicates_rejects_failed_resubmission(self):
        with (
            patch.object(driver, "create_session", return_value="/api/checkout/test"),
            patch.object(driver, "concurrent", return_value=[(200, {"paymentStatus": "PENDING"})]),
            patch.object(driver, "checkout_request", side_effect=[
                (200, {}), (500, {"code": "PAYMENT_INTERNAL_ERROR"}),
                (200, {"paymentStatus": "CAPTURED", "authorized": True}),
            ]),
            self.assertRaisesRegex(RuntimeError, "재제출.*HTTP 500 PAYMENT_INTERNAL_ERROR"),
        ):
            driver.checkout_duplicates("example")


class InterruptedPaymentChecks(unittest.TestCase):
    def test_retry_rejects_a_payment_id_for_another_order(self):
        with TemporaryDirectory() as directory:
            request_file = Path(directory) / "request.json"
            request_file.write_text(
                json.dumps({"body": {"orderRef": "saved-order"}, "attempt": "saved-key"}), encoding="utf-8"
            )
            with (
                patch.object(
                    driver, "signed",
                    return_value=(200, {"orderRef": "other-order", "paymentStatus": "PENDING", "authorized": False}),
                ) as signed,
                self.assertRaisesRegex(RuntimeError, "시험 주문 saved-order와 일치하지 않습니다"),
            ):
                driver.retry_interrupted(request_file, 1)
            signed.assert_called_once_with("GET", "/api/payments/1")


class PaymentResultPollingChecks(unittest.TestCase):
    def test_signed_lookup_reports_http_error_before_later_success(self):
        with (
            patch.object(driver, "signed", side_effect=[
                (500, {"code": "PAYMENT_INTERNAL_ERROR"}),
                (200, {"paymentStatus": "CAPTURED", "authorized": True}),
            ]) as signed,
            patch.object(driver.time, "sleep"),
            self.assertRaisesRegex(RuntimeError, "HTTP 500 PAYMENT_INTERNAL_ERROR"),
        ):
            driver.wait_for_payment(1, "CAPTURED")
        self.assertEqual(signed.call_count, 1)

    def test_checkout_lookup_reports_http_error_before_later_success(self):
        captured = (200, {"paymentStatus": "CAPTURED", "authorized": True})
        with (
            patch.object(driver, "create_session", return_value="/api/checkout/test"),
            patch.object(driver, "concurrent", return_value=[captured]),
            patch.object(driver, "checkout_request", side_effect=[
                (200, {}), captured, (500, {"code": "PAYMENT_INTERNAL_ERROR"}),
                captured, (200, {"orderRef": "example-checkout"}), captured,
            ]) as checkout,
            patch.object(driver.time, "sleep"),
            self.assertRaisesRegex(RuntimeError, "HTTP 500 PAYMENT_INTERNAL_ERROR"),
        ):
            driver.checkout_duplicates("example")
        self.assertEqual(checkout.call_count, 3)

    def test_signed_lookup_uses_remaining_time_for_each_request(self):
        with (
            patch.object(driver.time, "monotonic", side_effect=[0, 19.5]),
            patch.object(
                driver, "signed", return_value=(200, {"paymentStatus": "CAPTURED", "authorized": True})
            ) as signed,
        ):
            driver.wait_for_payment(1, "CAPTURED")
        signed.assert_called_once_with("GET", "/api/payments/1", timeout=0.5)
