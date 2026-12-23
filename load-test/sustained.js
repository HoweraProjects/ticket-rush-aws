// 持續負載（規格書第 10.2、10.3、12.3 節）
// 80% 讀取（活動詳情 60%、活動列表 10%、我的訂單 10%）、20% 搶票（每次新 key）。
// MODE=HOT：所有搶票集中在一個票種；MODE=SPREAD：分散到 10 個票種。容量給足，避免中途售完。
// 例：-e RATE=20 -e DURATION=5m -e MODE=HOT
import {
  adminSession, createEvent, loginIfNeeded, newKey, read, reconcile, reserveOnce, summarize,
} from './lib/common.js';

const RATE = Number(__ENV.RATE || 20);
const DURATION = __ENV.DURATION || '5m';
const MODE = (__ENV.MODE || 'HOT').toUpperCase();
const MAX_VUS = Number(__ENV.MAX_VUS || Math.max(50, RATE * 5));

export const options = {
  scenarios: {
    sustained: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.min(MAX_VUS, Math.max(10, RATE * 2)),
      maxVUs: MAX_VUS,
    },
  },
  thresholds: {
    'http_req_duration{type:read}': ['p(95)<1000'],
    'http_req_duration{type:reserve}': ['max>=0'],
    reserve_held_duration: ['p(95)<2000'],
    technical_failures: ['rate<0.01'],
    admission_rejects: ['rate>=0'],
  },
  setupTimeout: '120s',
};

export function setup() {
  const admin = adminSession();
  const now = Date.now();
  const ticketTypes = MODE === 'SPREAD'
    ? Array.from({ length: 10 }, (_, i) => ({ name: `區${i + 1}`, price: 1000, capacity: 100000 }))
    : [{ name: '熱門票種', price: 1000, capacity: 1000000 }];
  const event = createEvent(admin, {
    name: `k6 sustained ${MODE} ${new Date(now).toISOString()}`,
    saleStartAt: now - 60 * 1000,
    saleEndAt: now + 24 * 3600 * 1000,
    ticketTypes,
  });
  console.log(`sustained: RATE=${RATE}/s DURATION=${DURATION} MODE=${MODE} event=${event.eventId}`);
  return event;
}

export default function (data) {
  if (loginIfNeeded()) {
    return;
  }
  const r = Math.random();
  if (r < 0.6) {
    read(`/api/events/${data.eventId}`, 'event-detail');
  } else if (r < 0.7) {
    read('/api/events', 'event-list');
  } else if (r < 0.8) {
    read('/api/orders', 'my-orders');
  } else {
    const ids = data.ticketTypeIds;
    const ticketTypeId = ids[Math.floor(Math.random() * ids.length)];
    reserveOnce(ticketTypeId, newKey());
  }
}

export function teardown(data) {
  reconcile(adminSession(), data.eventId);
}

export function handleSummary(data) {
  return summarize(`sustained-${MODE.toLowerCase()}-${RATE}rps`, data);
}
