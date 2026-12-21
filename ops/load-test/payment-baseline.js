import crypto from "k6/crypto";
import encoding from "k6/encoding";
import exec from "k6/execution";
import http from "k6/http";
import { Counter } from "k6/metrics";

const origin = "http://127.0.0.1:18082";
const path = "/api/payments";
const merchant = "CAKESHOP";
const contentType = "application/json";
const runId = __ENV.DONWORRY_LOAD_TEST_RUN_ID || "";
const mode = __ENV.DONWORRY_LOAD_TEST_MODE || "baseline";

if ((__ENV.DONWORRY_LOAD_TEST_URL ?? origin) !== origin) {
  throw new Error("허용된 시험 주소는 http://127.0.0.1:18082입니다.");
}
if (!/^[a-f0-9]{32}$/.test(runId) || !["baseline", "smoke", "short", "restart", "spike", "sustain"].includes(mode)) {
  throw new Error("실행 ID 또는 시나리오가 잘못됐습니다. run-payment-baseline.py로 실행하세요.");
}

function loadTestKey() {
  try {
    const key = encoding.b64decode(__ENV.DONWORRY_MERCHANT_HMAC_CAKESHOP || "", "std");
    if (key.byteLength >= 32) return key;
  } catch {
    // 환경변수 값은 오류 메시지에 넣지 않는다.
  }
  throw new Error("시험용 가맹점 키는 Base64로 인코딩된 32바이트 이상이어야 합니다.");
}

const key = loadTestKey();
const postStarted = new Counter("payment_post_started");
const postResponses = new Counter("payment_post_responses");
const acceptedResponse = http.expectedStatuses(200, 202);
const warmupSeconds = mode === "smoke" ? 2 : mode === "short" ? 10 : 60;
const stageSeconds = mode === "smoke" ? 3 : mode === "short" ? 30 : 300;

function stage(rate, seconds, offset) {
  return {
    executor: "constant-arrival-rate",
    rate,
    timeUnit: "1s",
    duration: `${seconds}s`,
    startTime: `${offset}s`,
    preAllocatedVUs: rate * 5,
    gracefulStop: "5s",
  };
}

const profiles = {
  spike: [
    ["warmup", 10, 30],
    ["rate_10", 10, 30],
    ["rate_30", 30, 30],
    ["rate_60", 60, 30],
    ["spike_100", 100, 20],
  ],
  sustain: [
    ["warmup", 10, 30],
    ["sustain_60", 60, 300],
    ["cooldown_10", 10, 30],
  ],
  restart: [["restart", 100, 20]],
};
const profile = profiles[mode] ?? [
  ["warmup", 1, warmupSeconds],
  ["rate_1", 1, stageSeconds],
  ["rate_5", 5, stageSeconds],
  ["rate_10", 10, stageSeconds],
];
const scenarios = {};
const thresholds = {};
let offset = 0;
for (const [name, rate, duration] of profile) {
  scenarios[name] = stage(rate, duration, offset);
  if (mode === "spike" || mode === "sustain") {
    // 시험 중 급격한 오류·부하 생성 누락이 관찰되면 다음 단계로 진행하지 않는다.
    thresholds[`http_req_failed{scenario:${name}}`] = [
      { threshold: "rate<0.10", abortOnFail: true, delayAbortEval: `${offset + 10}s` },
    ];
    thresholds[`dropped_iterations{scenario:${name}}`] = [
      { threshold: `count<${Math.ceil(rate * duration * 0.10)}`, abortOnFail: true },
    ];
  }
  offset += duration;
}

export const options = {
  scenarios,
  thresholds,
  discardResponseBodies: true,
  maxRedirects: 0,
  systemTags: ["scenario", "status", "expected_response"],
  summaryTrendStats: ["count", "med", "p(95)", "p(99)"],
};

function uuid() {
  const bytes = new Uint8Array(crypto.randomBytes(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export default function () {
  const scenario = exec.scenario.name;
  const iteration = exec.scenario.iterationInTest;
  const stageIndex = profile.findIndex(([name]) => name === scenario);
  const customerRef = scenario === "restart"
    ? (BigInt("0x" + runId.slice(0, 12)) * 10000n + BigInt(iteration)).toString()
    : String(1_000_000 + stageIndex * 100_000 + iteration);
  const now = Date.now();
  const body = JSON.stringify({
    orderRef: `K6-${runId}-${scenario}-${iteration}`,
    customerRef,
    amount: 1000,
    orderCreatedAt: new Date(now - 1000).toISOString(),
  });
  const timestamp = String(Math.floor(now / 1000));
  const nonce = uuid();
  const attempt = uuid();
  const canonical = [
    "DONWORRY-HMAC-V1",
    merchant,
    timestamp,
    nonce,
    "POST",
    path,
    contentType,
    attempt,
    crypto.sha256(body, "hex"),
  ].join("\n");

  postStarted.add(1);
  const response = http.post(origin + path, body, {
    headers: {
      "Content-Type": contentType,
      "X-Merchant-Code": merchant,
      "X-Timestamp": timestamp,
      "X-Nonce": nonce,
      "X-Signature": crypto.hmac("sha256", key, canonical, "hex"),
      "Idempotency-Key": attempt,
    },
    redirects: 0,
    timeout: "5s",
    responseCallback: acceptedResponse,
  });
  postResponses.add(1, { status: String(response.status) });
}
