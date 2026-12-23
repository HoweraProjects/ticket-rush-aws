// 各壓測腳本共用（規格書第 3.3、10.2、12.3 節）
// - 每個 VU 一個使用者、一個自己的 cookie jar，第一次 iteration 先登入（type=login，不計入結果）
// - 每次 iteration 只送一個業務 HTTP 請求，iteration 到達率就等於請求率
// - 回應依第 3.3 節分類：成功、業務拒絕、准入拒絕、技術失敗
import http from 'k6/http';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

export const BASE_URL = (__ENV.BASE_URL || 'http://host.docker.internal:8080').replace(/\/+$/, '');
export const USER_PREFIX = __ENV.USER_PREFIX || 'load';
export const USER_PASSWORD = __ENV.USER_PASSWORD || '';
export const ADMIN_USER = __ENV.ADMIN_USER || 'admin';
export const ADMIN_PASSWORD = __ENV.ADMIN_PASSWORD || '';
export const REQUEST_TIMEOUT = __ENV.REQUEST_TIMEOUT || '10s';

// ---------- 自訂指標 ----------
/** 成功取得新保留（201）的延遲；第 10.2 節「新保留成功請求 P95 ≤ 2 秒」 */
export const reserveHeldDuration = new Trend('reserve_held_duration', true);
/** 非預期 5xx、逾時、連線錯誤；分母是實際送出的業務請求 */
export const technicalFailures = new Rate('technical_failures');
/** 429／503 TEMPORARILY_BUSY；同一個分母另外報告 */
export const admissionRejects = new Rate('admission_rejects');
/** 各節點承接的業務請求數（tag: node, type） */
export const nodeHits = new Counter('node_hits');
export const reserveResults = {
  held: new Counter('reserve_result_held'),
  replay: new Counter('reserve_result_replay'),
  sold_out: new Counter('reserve_result_sold_out'),
  not_on_sale: new Counter('reserve_result_not_on_sale'),
  key_conflict: new Counter('reserve_result_key_conflict'),
  busy: new Counter('reserve_result_busy'),
  error: new Counter('reserve_result_error'),
};

// ---------- 每個 VU 自己的狀態 ----------
const jar = new http.CookieJar();
let loggedIn = false;

export function usernameFor(index) {
  return `${USER_PREFIX}${String(index).padStart(4, '0')}`;
}

/** 這個 VU 對應的使用者（VU 編號從 1 開始，需小於等於建立的帳號數）。 */
export function myUsername() {
  return usernameFor(exec.vu.idInTest);
}

function csrfToken(cookieJar) {
  const values = cookieJar.cookiesForURL(BASE_URL)['XSRF-TOKEN'];
  return values && values.length ? values[0] : null;
}

function params(cookieJar, type, extraHeaders = {}) {
  const headers = { Accept: 'application/json', 'Content-Type': 'application/json', ...extraHeaders };
  const token = csrfToken(cookieJar);
  if (token) {
    headers['X-XSRF-TOKEN'] = token;
  }
  return { jar: cookieJar, headers, tags: { type }, timeout: REQUEST_TIMEOUT };
}

/** 用指定的 jar 登入；回傳是否成功。 */
export function loginWith(cookieJar, username, password, type = 'login') {
  http.get(`${BASE_URL}/api/csrf`, { jar: cookieJar, tags: { type } });
  const res = http.post(`${BASE_URL}/api/login`, JSON.stringify({ username, password }), params(cookieJar, type));
  return res.status === 200;
}

/** VU 第一次 iteration 呼叫：登入並回傳 true（呼叫端這次 iteration 就結束，不送業務請求）。 */
export function loginIfNeeded() {
  if (loggedIn) {
    return false;
  }
  loggedIn = loginWith(jar, myUsername(), USER_PASSWORD);
  if (!loggedIn) {
    console.error(`login failed for ${myUsername()}`);
    sleep(1);
  }
  return true;
}

export function newKey() {
  // UUID v4 格式，符合 Idempotency-Key 的 16～64 字元規則
  const hex = '0123456789abcdef';
  let s = '';
  for (let i = 0; i < 32; i++) {
    s += hex[Math.floor(Math.random() * 16)];
  }
  return `${s.slice(0, 8)}-${s.slice(8, 12)}-4${s.slice(13, 16)}-a${s.slice(17, 20)}-${s.slice(20)}`;
}

function recordNode(res, type) {
  const node = res.headers['X-Node-Id'] || 'unknown';
  nodeHits.add(1, { node, type });
  return node;
}

function errorCode(res) {
  try {
    return res.json('code');
  } catch {
    return null;
  }
}

// ---------- 業務請求 ----------
export function read(path, name) {
  const res = http.get(`${BASE_URL}${path}`, { ...params(jar, 'read'), tags: { type: 'read', name } });
  recordNode(res, 'read');
  const failed = res.status === 0 || res.status >= 500;
  technicalFailures.add(failed);
  admissionRejects.add(false);
  return res;
}

/** 送出一次搶票，回傳 { result, res, node }；result 依第 3.3 節分類。 */
export function reserveOnce(ticketTypeId, key) {
  const res = http.post(`${BASE_URL}/api/reservations`, JSON.stringify({ ticketTypeId }),
    params(jar, 'reserve', { 'Idempotency-Key': key }));
  const node = recordNode(res, 'reserve');
  const code = errorCode(res);
  let result;
  if (res.status === 201) {
    result = 'held';
    reserveHeldDuration.add(res.timings.duration);
  } else if (res.status === 200) {
    result = 'replay';
  } else if (res.status === 409 && code === 'SOLD_OUT') {
    result = 'sold_out';
  } else if (res.status === 409 && code === 'NOT_ON_SALE') {
    result = 'not_on_sale';
  } else if (res.status === 422) {
    result = 'key_conflict';
  } else if ((res.status === 429 || res.status === 503) && code === 'TEMPORARILY_BUSY') {
    result = 'busy';
  } else {
    result = 'error';
  }
  reserveResults[result].add(1, { node });
  technicalFailures.add(result === 'error');
  admissionRejects.add(result === 'busy');
  return { result, res, node };
}

/** 像前端一樣：429／503 依 Retry-After 加隨機延遲，用原 key 重試，直到拿到明確結果。 */
export function reserveUntilDefinitive(ticketTypeId, key, maxAttempts = 50) {
  let outcome;
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    outcome = reserveOnce(ticketTypeId, key);
    if (outcome.result !== 'busy') {
      return outcome;
    }
    const retryAfter = Number(outcome.res.headers['Retry-After'] || '1');
    sleep(retryAfter + Math.random());
  }
  return outcome;
}

/** 等到所有 VU 約定的起跑時間（毫秒時間戳）。 */
export function waitUntil(startAtMillis) {
  const waitMs = startAtMillis - Date.now();
  if (waitMs > 0) {
    sleep(waitMs / 1000);
  }
}

// ---------- 管理者操作（給 setup／teardown 用） ----------
export function adminSession() {
  const adminJar = new http.CookieJar();
  if (!ADMIN_PASSWORD) {
    throw new Error('請以 -e ADMIN_PASSWORD=... 提供管理者密碼');
  }
  if (!loginWith(adminJar, ADMIN_USER, ADMIN_PASSWORD, 'setup')) {
    throw new Error('管理者登入失敗');
  }
  return {
    post(path, body) {
      return http.post(`${BASE_URL}${path}`, body === undefined ? null : JSON.stringify(body), params(adminJar, 'setup'));
    },
    get(path) {
      return http.get(`${BASE_URL}${path}`, params(adminJar, 'setup'));
    },
  };
}

/** 建立並發布測試活動，回傳 { eventId, ticketTypeIds }。 */
export function createEvent(admin, { name, saleStartAt, saleEndAt, ticketTypes }) {
  const res = admin.post('/api/admin/events', {
    name,
    venue: 'k6',
    saleStartAt: new Date(saleStartAt).toISOString(),
    saleEndAt: new Date(saleEndAt).toISOString(),
    ticketTypes,
  });
  if (res.status !== 201) {
    throw new Error(`建立活動失敗：${res.status} ${res.body}`);
  }
  const event = res.json();
  return { eventId: event.id, ticketTypeIds: event.ticketTypes.map((t) => t.id) };
}

/** 對帳並把結果印出；回傳報告 JSON。 */
export function reconcile(admin, eventId) {
  const res = admin.get(`/api/admin/reconciliation?eventId=${eventId}`);
  const report = res.status === 200 ? res.json() : null;
  check(report, { '對帳一致（ok=true）': (r) => r !== null && r.ok === true });
  console.log(`reconciliation event ${eventId}: ${res.body}`);
  return report;
}

// ---------- 結果輸出 ----------
function metricValue(data, name, field) {
  const metric = data.metrics[name];
  return metric && metric.values ? metric.values[field] : undefined;
}

function fmt(value, digits = 1) {
  return value === undefined || value === null ? '-' : Number(value).toFixed(digits);
}

/** 精簡的文字摘要＋完整 JSON（寫到 results/）。 */
export function summarize(scriptName, data) {
  const lines = [];
  lines.push(`\n===== ${scriptName} =====`);
  lines.push(`HTTP 請求：${fmt(metricValue(data, 'http_reqs', 'count'), 0)}（${fmt(metricValue(data, 'http_reqs', 'rate'))}／秒，含登入與 setup）`);
  lines.push(`未能送出的 iterations：${fmt(metricValue(data, 'dropped_iterations', 'count') || 0, 0)}`);
  lines.push(`讀取 P95：${fmt(metricValue(data, 'http_req_duration{type:read}', 'p(95)'))} ms`);
  lines.push(`搶票（全部回應）P95：${fmt(metricValue(data, 'http_req_duration{type:reserve}', 'p(95)'))} ms`);
  lines.push(`新保留成功 P95：${fmt(metricValue(data, 'reserve_held_duration', 'p(95)'))} ms（樣本 ${fmt(metricValue(data, 'reserve_result_held', 'count') || 0, 0)}）`);
  lines.push(`技術失敗率：${fmt((metricValue(data, 'technical_failures', 'rate') || 0) * 100, 2)}%　准入拒絕率：${fmt((metricValue(data, 'admission_rejects', 'rate') || 0) * 100, 2)}%`);
  const results = Object.keys(reserveResults)
    .map((key) => `${key} ${fmt(metricValue(data, `reserve_result_${key}`, 'count') || 0, 0)}`)
    .join('、');
  lines.push(`搶票結果：${results}`);
  const thresholds = [];
  for (const [name, metric] of Object.entries(data.metrics)) {
    for (const [expr, result] of Object.entries(metric.thresholds || {})) {
      thresholds.push(`${result.ok ? 'PASS' : 'FAIL'}  ${name}: ${expr}`);
    }
  }
  if (thresholds.length) {
    lines.push('門檻：');
    thresholds.forEach((t) => lines.push(`  ${t}`));
  }
  const stamp = new Date().toISOString().replace(/[:.]/g, '-');
  return {
    stdout: lines.join('\n') + '\n',
    [`results/${scriptName}-${stamp}.json`]: JSON.stringify(data, null, 2),
  };
}
