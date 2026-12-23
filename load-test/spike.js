// 開賣尖峰（規格書第 12.3、12.4 節）
// 10 秒內升到尖峰並在那一刻開賣、維持 HOLD、30 秒內降下；容量設在尖峰中途會賣完，
// 可觀察「未開賣直接拒絕」「售完快取」「預約許可 429」三道關卡與擴縮的反應。
// 例：-e PEAK=200 -e HOLD=2m -e CAPACITY=2000 -e RESERVE_RATIO=0.5
import {
  adminSession, createEvent, loginIfNeeded, newKey, read, reconcile, reserveOnce, summarize,
} from './lib/common.js';

const PEAK = Number(__ENV.PEAK || 200);
const HOLD = __ENV.HOLD || '2m';
const CAPACITY = Number(__ENV.CAPACITY || 2000);
const RESERVE_RATIO = Number(__ENV.RESERVE_RATIO || 0.5);
const RAMP_SECONDS = 10;
const MAX_VUS = Number(__ENV.MAX_VUS || PEAK * 5);

export const options = {
  scenarios: {
    spike: {
      executor: 'ramping-arrival-rate',
      startRate: 1,
      timeUnit: '1s',
      preAllocatedVUs: Math.min(MAX_VUS, PEAK * 2),
      maxVUs: MAX_VUS,
      stages: [
        { target: PEAK, duration: `${RAMP_SECONDS}s` },
        { target: PEAK, duration: HOLD },
        { target: 0, duration: '30s' },
      ],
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
  // setup 結束後情境立刻開始，開賣時間落在升到尖峰的那一刻
  const saleStartAt = now + RAMP_SECONDS * 1000 + 2000;
  const event = createEvent(admin, {
    name: `k6 spike ${PEAK}/s ${new Date(now).toISOString()}`,
    saleStartAt,
    saleEndAt: now + 24 * 3600 * 1000,
    ticketTypes: [{ name: '開賣票', price: 1000, capacity: CAPACITY }],
  });
  console.log(`spike: PEAK=${PEAK}/s HOLD=${HOLD} CAPACITY=${CAPACITY} sale opens ${new Date(saleStartAt).toISOString()}`);
  return event;
}

export default function (data) {
  if (loginIfNeeded()) {
    return;
  }
  if (Math.random() < RESERVE_RATIO) {
    reserveOnce(data.ticketTypeIds[0], newKey());
  } else {
    read(`/api/events/${data.eventId}`, 'event-detail');
  }
}

export function teardown(data) {
  reconcile(adminSession(), data.eventId);
}

export function handleSummary(data) {
  return summarize(`spike-${PEAK}rps`, data);
}
