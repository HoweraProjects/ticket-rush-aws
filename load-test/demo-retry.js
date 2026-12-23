// 現場展示：同一把 key 送 20 次只產生 1 筆訂單（規格書第 12.3 節、C03）
// 模擬使用者狂按或網路逾時後一直重送。
import { check } from 'k6';
import {
  adminSession, createEvent, loginIfNeeded, myUsername, newKey, reconcile, reserveOnce, summarize,
} from './lib/common.js';

const SENDS = Number(__ENV.SENDS || 20);

export const options = {
  scenarios: {
    retry: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '1m' },
  },
  thresholds: {
    technical_failures: ['rate<0.01'],
    checks: ['rate==1'],
  },
};

export function setup() {
  const admin = adminSession();
  const now = Date.now();
  return createEvent(admin, {
    name: `同一把 key 重送 ${new Date(now).toISOString()}`,
    saleStartAt: now - 1000,
    saleEndAt: now + 3600 * 1000,
    ticketTypes: [{ name: '一般票', price: 1000, capacity: 10 }],
  });
}

export default function (data) {
  loginIfNeeded();
  const key = newKey();
  const statuses = [];
  const orderIds = new Set();
  for (let i = 0; i < SENDS; i++) {
    const { res } = reserveOnce(data.ticketTypeIds[0], key);
    statuses.push(res.status);
    if (res.status === 200 || res.status === 201) {
      orderIds.add(res.json('orderId'));
    }
  }
  console.log(`${myUsername()} sent key ${key} ${SENDS} times → statuses ${statuses.join(',')}; order ids ${[...orderIds].join(',')}`);
  check(statuses, {
    '第一次 201、其餘都是 200 回播': (s) => s[0] === 201 && s.slice(1).every((x) => x === 200),
  });
  check(orderIds, { '只有一筆訂單': (ids) => ids.size === 1 });
}

export function teardown(data) {
  const report = reconcile(adminSession(), data.eventId);
  check(report, { '只扣了一張': (r) => r && r.ticketTypes[0].available === 9 && r.ticketTypes[0].held === 1 });
}

export function handleSummary(data) {
  return summarize('demo-retry', data);
}
