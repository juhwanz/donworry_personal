import crypto from "k6/crypto";
import encoding from "k6/encoding";
import exec from "k6/execution";
import http from "k6/http";
import { sleep } from "k6";
import { Counter } from "k6/metrics";

const origin = "http://127.0.0.1:18082";
const receiver = "http://127.0.0.1:18083";
const merchant = "CAKESHOP";
const runId = __ENV.DONWORRY_LOAD_TEST_RUN_ID || "";
const mode = __ENV.DONWORRY_LOAD_TEST_MODE || "smoke";
const webhookMode = __ENV.DONWORRY_CHECKOUT_WEBHOOK || "webhook";
const contentType = "application/json";
const sessionPath = "/api/payment-sessions";

if ((__ENV.DONWORRY_LOAD_TEST_URL ?? origin) !== origin) {
  throw new Error("허용된 시험 주소는 http://127.0.0.1:18082입니다.");
}
if (!/^[a-f0-9]{32}$/.test(runId) || !["smoke", "measure", "one"].includes(mode)) {
  throw new Error("32자리 소문자 16진 실행 ID와 smoke, measure 또는 one을 지정하세요.");
}
if (!["webhook", "retry-once", "always-fail"].includes(webhookMode)) {
  throw new Error("웹훅 수신 모드가 잘못됐습니다.");
}

function loadTestKey() {
  try {
    const key = encoding.b64decode(__ENV.DONWORRY_MERCHANT_HMAC_CAKESHOP || "", "std");
    if (key.byteLength >= 32) return key;
  } catch {
    // 오류 메시지에 키를 넣지 않는다.
  }
  throw new Error("시험용 가맹점 키는 Base64로 인코딩된 32바이트 이상이어야 합니다.");
}

const key = loadTestKey();
const started = new Counter("checkout_orders_started");
const completed = new Counter("checkout_orders_captured");
const incomplete = new Counter("checkout_orders_incomplete");
const warmupSeconds = mode === "smoke" ? 2 : 15;
const stageSeconds = mode === "smoke" ? 3 : 30;
const stageNames = ["warmup", "rate_1", "rate_5", "rate_10"];

function stage(rate, duration, startTime) {
  return {
    executor: "constant-arrival-rate",
    rate,
    timeUnit: "1s",
    duration: `${duration}s`,
    startTime: `${startTime}s`,
    preAllocatedVUs: rate * 5,
    gracefulStop: "15s",
  };
}

export const options = {
  scenarios: mode === "one" ? {
    one: { executor: "shared-iterations", vus: 1, iterations: 1, maxDuration: "30s" },
  } : {
    warmup: stage(1, warmupSeconds, 0),
    rate_1: stage(1, stageSeconds, warmupSeconds),
    rate_5: stage(5, stageSeconds, warmupSeconds + stageSeconds),
    rate_10: stage(10, stageSeconds, warmupSeconds + stageSeconds * 2),
  },
  thresholds: {
    checkout_orders_incomplete: ["count==0"],
    dropped_iterations: ["count==0"],
    http_req_failed: ["rate==0"],
  },
  discardResponseBodies: true,
  maxRedirects: 0,
  systemTags: ["name", "scenario", "status", "expected_response"],
  summaryTrendStats: ["count", "med", "p(95)", "p(99)"],
};

function uuid() {
  const bytes = new Uint8Array(crypto.randomBytes(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function request(method, path, name, body = null, headers = {}) {
  const response = http.request(method, origin + path, body, {
    headers,
    tags: { name },
    timeout: "3s",
    responseType: "text",
    responseCallback: http.expectedStatuses(200),
  });
  if (response.status !== 200) return null;
  try {
    return response.json();
  } catch {
    return null;
  }
}

function createSession(orderRef, customerRef) {
  const now = Date.now();
  const body = JSON.stringify({
    orderRef,
    customerRef,
    amount: 1000,
    orderCreatedAt: new Date(now - 1000).toISOString(),
    orderName: "로컬 시험 주문",
    successUrl: receiver + "/success",
    failUrl: receiver + "/fail",
    notifyUrl: receiver + "/" + webhookMode,
  });
  const timestamp = String(Math.floor(now / 1000));
  const nonce = uuid();
  const attempt = uuid();
  const canonical = [
    "DONWORRY-HMAC-V1", merchant, timestamp, nonce, "POST", sessionPath,
    contentType, attempt, crypto.sha256(body, "hex"),
  ].join("\n");
  return request("POST", sessionPath, "session_create", body, {
    "Content-Type": contentType,
    "X-Merchant-Code": merchant,
    "X-Timestamp": timestamp,
    "X-Nonce": nonce,
    "X-Signature": crypto.hmac("sha256", key, canonical, "hex"),
    "Idempotency-Key": attempt,
  });
}

function checkout(orderRef, customerRef) {
  const session = createSession(orderRef, customerRef);
  if (!/^pss_[a-fA-F0-9]{32}$/.test(session?.sessionKey || "")) return false;

  const path = "/api/checkout/" + session.sessionKey;
  const opened = request("GET", path, "checkout_open");
  if (opened?.orderRef !== orderRef || opened?.amount !== 1000 || opened?.expired) return false;

  const submitted = request("POST", path + "/payments", "checkout_submit",
    JSON.stringify({ card: "A", deviceId: uuid() }), { "Content-Type": contentType });
  if (!submitted) return false;

  const deadline = Date.now() + 10000;
  do {
    const result = request("GET", path + "/result", "checkout_result");
    if (result?.paymentStatus === "CAPTURED") return result.authorized === true;
    if (!result || (result.paymentStatus && result.paymentStatus !== "PENDING")) return false;
    sleep(0.5);
  } while (Date.now() < deadline);
  return false;
}

export default function () {
  const scenario = exec.scenario.name;
  const iteration = exec.scenario.iterationInTest;
  const stage = stageNames.indexOf(scenario) + 1;
  const customerPrefix = BigInt("0x" + runId.slice(0, 12)) * 10000n;
  const customerRef = (customerPrefix + BigInt(stage * 1000 + iteration + 1)).toString();
  const orderRef = `K6-CHECKOUT-${runId}-${scenario}-${iteration}`;
  started.add(1);
  const captured = checkout(orderRef, customerRef);
  completed.add(captured ? 1 : 0);
  incomplete.add(captured ? 0 : 1);
}
