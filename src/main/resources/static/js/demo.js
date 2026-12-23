// 展示控制台（/demo.html）：輪詢管理 API，即時呈現流量閘門、Auto Scaling 與各節點狀態、延遲、對帳與事件時間線；
// 每一秒的狀態都記錄下來，可下載成 JSON，之後載入重播（規格書第 8 節）。
// 搶票計數與延遲存在各節點的記憶體（GET /api/admin/runtime），經 ALB 每次可能由不同節點回應，所以依節點分開保存再加總。
(async () => {
  const { el } = App;
  const RUNTIME_POLL_MS = 500;
  const RECONCILE_POLL_MS = 3000;
  const EVENTS_POLL_MS = 3000;
  const CLUSTER_POLL_MS = 5000;
  const NODE_STALE_MS = 10000;
  const CHART_SECONDS = 120;
  const MAX_FRAMES = 7200; // 最多記錄 2 小時
  const RECORD_VERSION = 1;
  const SVG_NS = 'http://www.w3.org/2000/svg';
  const EVENT_STATUS = { PUBLISHED: '販售中', CLOSED: '已結束' };
  const NODE_COLORS = ['#6aa8ff', '#f2b14c', '#b39dff', '#4cc38a', '#ff6b7f', '#8b9bb4'];
  const DATA_NOTE = '測試帳號、活動與訂單為合成資料，付款為模擬金流；數字來自實際執行中的系統';

  // 圖表與圖例的分類：設計內的「請稍後重試」和真正的錯誤分開
  const CATEGORIES = [
    { key: 'held', label: '成功保留', outcomes: ['HELD'] },
    { key: 'soldOut', label: '售完', outcomes: ['SOLD_OUT_DB', 'SOLD_OUT_CACHE'] },
    { key: 'retry', label: '請稍後重試（429／503）', outcomes: ['BUSY_ADMISSION', 'BUSY_USER_IN_FLIGHT', 'BUSY_DB'] },
    { key: 'notOnSale', label: '不在販售時間', outcomes: ['NOT_ON_SALE'] },
    { key: 'replay', label: '重送回播', outcomes: ['REPLAY', 'KEY_CONFLICT'] },
    { key: 'error', label: '系統錯誤', outcomes: ['ERROR'] },
  ];

  // 規格書第 3.1 節的關卡順序；db 表示已進入寫入交易
  const GATES = [
    { label: '① 尚未開賣／已結束', note: '開賣時間有快取，直接拒絕', outcomes: ['NOT_ON_SALE'], cat: 'notOnSale' },
    { label: '② 同一人已有請求在處理', note: '429，稍後用原 key 重試', outcomes: ['BUSY_USER_IN_FLIGHT'], cat: 'retry' },
    { label: '③ 預約許可已滿（每台 8 個）', note: '429＋Retry-After', outcomes: ['BUSY_ADMISSION'], cat: 'retry' },
    { label: '④ 同一把 key 已有訂單', note: '回傳原訂單，不再扣票', outcomes: ['REPLAY', 'KEY_CONFLICT'], cat: 'replay' },
    { label: '⑤ 售完快取', note: '剛賣完的 2 秒內直接回答', outcomes: ['SOLD_OUT_CACHE'], cat: 'soldOut' },
    { label: '成功保留', outcomes: ['HELD'], cat: 'held', db: true },
    { label: '資料庫判定售完', outcomes: ['SOLD_OUT_DB'], cat: 'soldOut', db: true },
    { label: '鎖等待逾時', note: '503，稍後用原 key 重試', outcomes: ['BUSY_DB'], cat: 'retry', db: true },
    { label: '系統錯誤', outcomes: ['ERROR'], cat: 'error', db: true },
  ];
  const DB_WRITE_OUTCOMES = ['HELD', 'SOLD_OUT_DB', 'BUSY_DB', 'ERROR'];

  await App.requireLogin({ requireAdmin: true });

  const $ = (id) => document.getElementById(id);
  const pageStartedAt = Date.now(); // 用來分辨「開頁之後才發生」的事件

  // ---------- 即時狀態 ----------
  const live = {
    nodes: new Map(), // nodeId → { id, snapshot, lastSeen, prev, baseline, carried, stale }
    buckets: new Map(), // 秒 → { 分類: 次數 }
    timeline: [], // { at, text, kind }
    frames: [], // 每秒一筆，供圖表、下載與重播
    lastFrameSecond: Math.floor(Date.now() / 1000) - 1,
    resetAt: 0,
    events: [],
    selectedEventId: Number(App.param('eventId')) || null,
    report: null,
    reportAt: 0,
    cluster: null,
    lastRuntimeAt: 0,
  };
  let eventsSignature = '';
  const saleOpenLogged = new Set();
  const eventFirstSeen = new Map(); // 活動 id → 第一次在列表看到的時間
  const seenActivities = new Set();
  const nodeColors = new Map();

  /** 重播狀態：{ name, record, index, playing, speed, timer } */
  let replay = null;

  // ---------- 小工具 ----------
  const fmt = (n) => Math.round(n).toLocaleString('zh-TW');
  const clock = (ms) => new Date(ms).toLocaleTimeString('zh-TW', { hour12: false });
  const sum = (counters, outcomes) => outcomes.reduce((n, o) => n + ((counters || {})[o] || 0), 0);
  const total = (counters) => Object.values(counters || {}).reduce((a, b) => a + b, 0);

  function svg(tag, attrs, ...children) {
    const node = document.createElementNS(SVG_NS, tag);
    for (const [key, value] of Object.entries(attrs)) {
      node.setAttribute(key, value);
    }
    node.append(...children);
    return node;
  }

  function colorFor(id) {
    if (!nodeColors.has(id)) {
      nodeColors.set(id, NODE_COLORS[nodeColors.size % NODE_COLORS.length]);
    }
    return nodeColors.get(id);
  }

  function log(text, kind = 'info', at = Date.now()) {
    live.timeline.push({ at, text, kind });
    if (live.timeline.length > 1000) {
      live.timeline.shift();
    }
  }

  function selectedEvent() {
    return live.events.find((e) => e.id === live.selectedEventId) || null;
  }

  /** 某節點自「重新計數」以來的計數；節點重啟前已累計的部分保留在 carried */
  function countsSinceReset(node) {
    const out = { ...node.carried };
    for (const [key, value] of Object.entries(node.prev)) {
      out[key] = (out[key] || 0) + Math.max(0, value - (node.baseline[key] || 0));
    }
    return out;
  }

  function liveTotals() {
    const out = {};
    for (const node of live.nodes.values()) {
      for (const [key, value] of Object.entries(countsSinceReset(node))) {
        out[key] = (out[key] || 0) + value;
      }
    }
    return out;
  }

  const isOnline = (node, now) => now - node.lastSeen < NODE_STALE_MS;

  // ---------- 資料更新 ----------
  function addToBucket(now, delta) {
    const second = Math.floor(now / 1000);
    const bucket = live.buckets.get(second) || {};
    for (const cat of CATEGORIES) {
      bucket[cat.key] = (bucket[cat.key] || 0) + sum(delta, cat.outcomes);
    }
    live.buckets.set(second, bucket);
  }

  function onRuntime(snapshot) {
    const now = Date.now();
    const counters = snapshot.reservationResults || {};
    let node = live.nodes.get(snapshot.nodeId);
    if (!node) {
      // 重新計數後不久才第一次看到的節點，視為原本就在，從看到的數字起算；之後才出現的是新節點，全部計入
      const existedAtReset = live.resetAt > 0 && now - live.resetAt < NODE_STALE_MS;
      node = { id: snapshot.nodeId, baseline: existedAtReset ? { ...counters } : {}, prev: { ...counters }, carried: {} };
      live.nodes.set(snapshot.nodeId, node);
      colorFor(node.id);
      if (now - pageStartedAt > NODE_STALE_MS) {
        log(`新節點 ${node.id} 開始回應`, 'node');
      }
    } else {
      const delta = {};
      let restarted = false;
      for (const [key, value] of Object.entries(counters)) {
        const before = node.prev[key] || 0;
        if (value < before) {
          restarted = true;
        }
        delta[key] = Math.max(0, value - before);
      }
      if (restarted) {
        // 節點重啟後記憶體計數歸零：先把重啟前的部分留下，總數才不會倒退
        node.carried = countsSinceReset(node);
        node.baseline = {};
        addToBucket(now, counters);
        log(`節點 ${node.id} 重新啟動${node.stale ? '後恢復回應' : ''}`, 'node');
      } else {
        addToBucket(now, delta);
        if (node.stale) {
          log(`節點 ${node.id} 恢復回應`, 'node');
        }
      }
    }
    node.prev = { ...counters };
    node.snapshot = snapshot;
    node.lastSeen = now;
    node.stale = false;
    live.lastRuntimeAt = now;
  }

  async function pollRuntime() {
    const res = await Api.get('/api/admin/runtime', { timeoutMs: 4000 });
    if (res.status === 401) {
      App.goLogin();
      return;
    }
    if (res.ok) {
      onRuntime(res.data);
    }
  }

  function selectEvent(id, reason) {
    if (id === live.selectedEventId) {
      return;
    }
    live.selectedEventId = id;
    live.report = null;
    const event = selectedEvent();
    if (event) {
      log(`${reason}：#${event.id} ${event.name}（開賣 ${clock(Date.parse(event.saleStartAt))}）`, 'step');
    }
    renderEventOptions(true);
  }

  async function pollEvents() {
    const res = await Api.get('/api/admin/events', { timeoutMs: 5000 });
    if (!res.ok) {
      return;
    }
    live.events = res.data;
    for (const event of live.events) {
      if (!eventFirstSeen.has(event.id)) {
        eventFirstSeen.set(event.id, Date.now());
      }
    }
    if (live.events.length === 0) {
      return;
    }
    const newest = live.events.reduce((a, b) => (b.id > a.id ? b : a));
    if (!live.selectedEventId || !selectedEvent()) {
      selectEvent(newest.id, '觀察活動');
    } else if ($('follow-latest').checked && newest.id !== live.selectedEventId) {
      selectEvent(newest.id, '切到新建立的活動');
    }
    renderEventOptions(false);
  }

  async function pollReconcile() {
    const eventId = live.selectedEventId;
    if (!eventId) {
      return;
    }
    const res = await Api.get(`/api/admin/reconciliation?eventId=${eventId}`, { timeoutMs: 5000 });
    if (!res.ok || eventId !== live.selectedEventId) {
      return;
    }
    const previous = live.report && live.report.eventId === eventId ? live.report : null;
    live.report = res.data;
    live.reportAt = Date.now();
    if (previous && previous.ok !== live.report.ok) {
      log(live.report.ok ? '對帳恢復一致' : '對帳出現差異', live.report.ok ? 'good' : 'bad');
    }
    const available = (r) => r.ticketTypes.reduce((n, t) => n + t.available, 0);
    if (previous && available(previous) > 0 && available(live.report) === 0) {
      log(`活動 #${eventId} 的票已全部被保留或確認`, 'step');
    }
  }

  /** 比對前後兩次的 Auto Scaling 狀態，把擴縮與健康變化寫進時間線 */
  function logClusterChanges(before, after) {
    if (!after.available) {
      return;
    }
    if (before && before.available && before.desiredCapacity !== after.desiredCapacity) {
      const kind = after.desiredCapacity > before.desiredCapacity ? '擴容' : '縮容';
      log(`Auto Scaling ${kind}：目標台數 ${before.desiredCapacity} → ${after.desiredCapacity}`, 'node');
    }
    const old = new Map(((before && before.instances) || []).map((i) => [i.instanceId, i]));
    for (const instance of after.instances) {
      const prev = old.get(instance.instanceId);
      if (before && before.available && !prev) {
        log(`執行個體 ${instance.instanceId} 加入（${instance.lifecycleState || '-'}）`, 'node');
      }
      if (prev && prev.targetState !== instance.targetState) {
        if (instance.targetState === 'healthy') {
          log(`${instance.instanceId} 通過 ALB 健康檢查，開始接單`, 'good');
        } else if (instance.targetState === 'draining') {
          log(`${instance.instanceId} 從 ALB 移除中（draining）`, 'node');
        } else if (instance.targetState === 'unhealthy') {
          log(`${instance.instanceId} 健康檢查失敗`, 'bad');
        }
      }
      old.delete(instance.instanceId);
    }
    if (before && before.available) {
      for (const id of old.keys()) {
        log(`執行個體 ${id} 已離開`, 'node');
      }
    }
    for (const activity of after.activities) {
      const key = `${activity.startTime}|${activity.description}`;
      if (!seenActivities.has(key)) {
        seenActivities.add(key);
        const at = Date.parse(activity.startTime);
        if (at > pageStartedAt) {
          log(`擴縮活動：${activity.description}`, 'node', at);
        }
      }
    }
  }

  async function pollCluster() {
    const res = await Api.get('/api/admin/cluster', { timeoutMs: 8000 });
    if (!res.ok) {
      return;
    }
    logClusterChanges(live.cluster, res.data);
    live.cluster = res.data;
  }

  // ---------- 畫面資料（即時與重播共用） ----------
  function reportSummary(report, reportAt) {
    if (!report) {
      return null;
    }
    const s = { eventId: report.eventId, ok: report.ok, checkedAt: reportAt, capacity: 0, available: 0, held: 0,
      confirmed: 0, diff: 0, overdue: 0, payments: report.payments };
    for (const row of report.ticketTypes) {
      s.capacity += row.capacity;
      s.available += row.available;
      s.held += row.held;
      s.confirmed += row.confirmed;
      s.diff += Math.abs(row.diff);
      s.overdue += row.overdueHeld;
    }
    return s;
  }

  function clusterSummary(cluster) {
    if (!cluster) {
      return null;
    }
    return {
      available: cluster.available, reason: cluster.reason, minSize: cluster.minSize,
      desiredCapacity: cluster.desiredCapacity, maxSize: cluster.maxSize, inService: cluster.inService,
      healthyTargets: cluster.healthyTargets,
      instances: (cluster.instances || []).map((i) => ({ instanceId: i.instanceId, lifecycleState: i.lifecycleState,
        targetState: i.targetState })),
    };
  }

  function liveNodeViews(now) {
    return [...live.nodes.values()].sort((a, b) => a.id.localeCompare(b.id)).map((node) => {
      const s = node.snapshot;
      const latency = (s.latency && s.latency.reservation) || null;
      return {
        id: node.id, online: isOnline(node, now), lastSeen: node.lastSeen,
        admission: s.admission, pool: s.connectionPool, usersInFlight: s.usersInFlight,
        handled: total(countsSinceReset(node)), replays: countsSinceReset(node).REPLAY || 0,
        released: s.expiry.released, appVersion: s.appVersion,
        p95: latency && latency.count > 0 ? latency.p95 : null, latencyCount: latency ? latency.count : 0,
      };
    });
  }

  function liveEventName() {
    const event = selectedEvent();
    return event ? `#${event.id} ${event.name}` : null;
  }

  /** 每過完一秒記一筆；buckets 依觀察時間歸到秒，過完的秒數不會再變 */
  function pushFrames(now) {
    const second = Math.floor(now / 1000) - 1;
    while (live.lastFrameSecond < second) {
      live.lastFrameSecond++;
      const t = live.lastFrameSecond * 1000;
      live.frames.push({
        t,
        bucket: live.buckets.get(live.lastFrameSecond) || {},
        totals: liveTotals(),
        nodes: liveNodeViews(now),
        report: reportSummary(live.report, live.reportAt),
        cluster: clusterSummary(live.cluster),
        event: liveEventName(),
      });
      live.buckets.delete(live.lastFrameSecond);
      if (live.frames.length > MAX_FRAMES) {
        live.frames.shift();
      }
    }
  }

  function liveView(now) {
    return {
      mode: 'live', now, end: live.lastFrameSecond * 1000,
      totals: liveTotals(), nodes: liveNodeViews(now),
      report: reportSummary(live.report, live.reportAt), cluster: clusterSummary(live.cluster),
      frames: live.frames.slice(-CHART_SECONDS), timeline: live.timeline,
    };
  }

  function replayView() {
    const { record, index } = replay;
    const frame = record.frames[index];
    return {
      mode: 'replay', now: frame.t, end: frame.t,
      totals: frame.totals, nodes: frame.nodes, report: frame.report, cluster: frame.cluster, event: frame.event,
      frames: record.frames.slice(Math.max(0, index - CHART_SECONDS + 1), index + 1),
      timeline: record.timeline.filter((e) => e.at < frame.t + 1000),
    };
  }

  // ---------- 畫面 ----------
  function renderEventOptions(force) {
    const select = $('event-select');
    const signature = live.events.map((e) => `${e.id}:${e.status}`).join(',');
    if (force || signature !== eventsSignature) {
      eventsSignature = signature;
      select.replaceChildren(...live.events.map((e) =>
        el('option', { value: e.id }, `#${e.id} ${e.name}（${EVENT_STATUS[e.status] || e.status}）`)));
    }
    if (live.selectedEventId) {
      select.value = String(live.selectedEventId);
    }
  }

  function renderStatus(v) {
    const pill = $('live');
    const online = v.nodes.filter((n) => n.online).length;
    if (v.mode === 'replay') {
      pill.className = 'pill pill-replay';
      pill.textContent = `重播 · ${new Date(v.now).toLocaleString('zh-TW', { hour12: false })}`;
      $('replay-clock').textContent = `${clock(v.now)}（${replay.index + 1}／${replay.record.frames.length} 秒）`;
    } else if (live.lastRuntimeAt && v.now - live.lastRuntimeAt < 3000) {
      pill.className = 'pill pill-ok';
      pill.textContent = `即時 · ${online} 個節點回應中 · ${clock(live.lastRuntimeAt)} 更新`;
    } else {
      pill.className = 'pill pill-bad';
      pill.textContent = live.lastRuntimeAt ? `連線中斷，重試中（最後更新 ${clock(live.lastRuntimeAt)}）` : '連線中…';
    }
    const c = v.cluster;
    if (c && c.available) {
      $('flow-nodes').textContent = `應用節點 · 目標 ${c.desiredCapacity}／可服務 ${c.healthyTargets}`;
      $('flow-nodes-sub').textContent = `Auto Scaling ${c.minSize}～${c.maxSize} 台 · 回應中 ${online}`;
    } else {
      $('flow-nodes').textContent = `應用節點 × ${online}`;
      $('flow-nodes-sub').textContent = 'EC2 Auto Scaling 1～3 台';
    }
    $('flow-db').textContent = v.report ? (v.report.ok ? '對帳一致' : '對帳有差異') : '對帳 –';
  }

  function renderHero(v) {
    const big = $('oversell-big');
    const r = v.report;
    if (!r) {
      big.className = 'big';
      big.textContent = '–';
      $('oversell-caption').textContent = '等待第一次對帳…';
      $('inventory-bar').replaceChildren();
      $('inventory-legend').replaceChildren();
    } else {
      big.className = r.ok ? 'big ok' : 'big bad';
      big.textContent = r.ok ? '差異 0' : `差異 ${fmt(r.diff)}`;
      $('oversell-caption').textContent =
        `活動 #${r.eventId} 容量 ${fmt(r.capacity)} 張 · 資料庫快照 ${Math.max(0, Math.round((v.now - r.checkedAt) / 1000))} 秒前核對`;
      const parts = [
        ['已確認', r.confirmed, 's-confirmed'],
        ['保留中', r.held, 's-holding'],
        ['剩餘', r.available, 's-available'],
      ];
      $('inventory-bar').replaceChildren(...parts.slice(0, 2).map(([, n, cls]) =>
        el('i', { class: cls, style: `width:${r.capacity ? (n / r.capacity) * 100 : 0}%` })));
      $('inventory-legend').replaceChildren(...parts.map(([label, n, cls]) =>
        el('span', {}, el('i', { class: `dot ${cls}` }), label, el('b', {}, fmt(n)))));
    }

    const all = total(v.totals);
    const writes = sum(v.totals, DB_WRITE_OUTCOMES);
    $('shield-big').textContent = all ? `${(((all - writes) / all) * 100).toFixed(1)}%` : '–';
    $('shield-caption').textContent = !all ? '還沒有搶票請求'
      : writes === all ? `${fmt(all)} 筆搶票請求都進入寫入交易（票還充足、沒有擁擠時，每筆都要扣庫存，屬正常）`
        : `${fmt(all)} 筆搶票請求中，只有 ${fmt(writes)} 筆進入寫入交易`;

    const replays = (v.totals || {}).REPLAY || 0;
    // 重送落在不同節點仍能回播，正是「狀態不放在單一主機」的證據
    const replayNodes = v.nodes.filter((n) => n.replays > 0).length;
    $('replay-big').textContent = `${fmt(replays)} 次`;
    $('replay-caption').textContent = replays
      ? `${replayNodes > 1 ? `重送分散在 ${replayNodes} 個節點，` : ''}都回傳原本那筆訂單，沒有再扣票${r ? `；對帳${r.ok ? '仍一致' : '有差異'}` : ''}`
      : '還沒有重送（展示步驟 3：demo-retry.js）';
  }

  function niceMax(value) {
    const exp = 10 ** Math.floor(Math.log10(value));
    for (const m of [1, 2, 5, 10]) {
      if (value <= m * exp) {
        return m * exp;
      }
    }
    return 10 * exp;
  }

  /** 共用的折線圖：lines 為 [{ cls 或 color, points: [[t, 值或 null], …] }]，值為 null 的地方斷開 */
  function drawChart(target, v, lines, unit) {
    const W = 720;
    const H = 220;
    const L = 48;
    const R = 12;
    const T = 12;
    const B = 26;
    const iw = W - L - R;
    const ih = H - T - B;
    const start = v.end - (CHART_SECONDS - 1) * 1000;
    const xOf = (t) => L + (iw * (t - start)) / ((CHART_SECONDS - 1) * 1000);
    const values = lines.flatMap((l) => l.points.map(([, y]) => y).filter((y) => y !== null));
    const max = niceMax(Math.max(1, ...values));
    const yOf = (y) => T + ih * (1 - y / max);

    const children = [];
    for (let i = 0; i <= 4; i++) {
      const y = T + (ih * i) / 4;
      const value = max * (1 - i / 4);
      children.push(
        svg('line', { class: 'grid', x1: L, x2: W - R, y1: y, y2: y }),
        svg('text', { x: L - 6, y: y + 4, 'text-anchor': 'end' },
          (Number.isInteger(value) ? String(value) : value.toFixed(1)) + (i === 0 ? unit : '')));
    }
    for (const [offset, label] of [[CHART_SECONDS - 1, '−2 分'], [59, '−1 分'], [0, v.mode === 'replay' ? clock(v.end) : '現在']]) {
      children.push(svg('text', { x: xOf(v.end - offset * 1000), y: H - 6, 'text-anchor': offset === 0 ? 'end' : 'middle' }, label));
    }
    for (const entry of v.timeline) {
      if (entry.at >= start && entry.at <= v.end + 999) {
        const x = xOf(Math.min(entry.at, v.end));
        children.push(svg('line', { class: 'marker', x1: x, x2: x, y1: T, y2: T + ih }));
      }
    }
    for (const line of lines) {
      let run = [];
      const flush = () => {
        if (run.length > 1) {
          const attrs = { points: run.join(' ') };
          if (line.cls) {
            attrs.class = line.cls;
          } else {
            attrs.stroke = line.color;
          }
          children.push(svg('polyline', attrs));
        }
        run = [];
      };
      for (const [t, y] of line.points) {
        if (y === null || t < start) {
          flush();
        } else {
          run.push(`${xOf(t).toFixed(1)},${yOf(y).toFixed(1)}`);
        }
      }
      flush();
    }
    target.replaceChildren(...children);
  }

  function renderResultsChart(v) {
    // 各節點的計數輪流更新，原始的每秒值會忽高忽低，所以畫 3 秒移動平均
    const lines = CATEGORIES.map((cat) => {
      const raw = v.frames.map((f) => (f.bucket || {})[cat.key] || 0);
      const points = v.frames.map((f, i) => {
        const window = raw.slice(Math.max(0, i - 2), i + 1);
        return [f.t, window.reduce((a, b) => a + b, 0) / window.length];
      });
      return { cls: `s-${cat.key}`, points, any: raw.some((n) => n > 0) };
    }).filter((l) => l.any);
    drawChart($('chart'), v, lines, '');
  }

  function renderLatencyChart(v) {
    const ids = [...new Set(v.frames.flatMap((f) => (f.nodes || []).map((n) => n.id)))].sort();
    const lines = ids.map((id) => ({
      color: colorFor(id),
      points: v.frames.map((f) => {
        const node = (f.nodes || []).find((n) => n.id === id);
        return [f.t, node && node.online && node.p95 !== null && node.p95 !== undefined ? node.p95 : null];
      }),
    }));
    drawChart($('latency-chart'), v, lines, ' ms');
    $('latency-legend').replaceChildren(...(ids.length ? ids.map((id) => {
      const node = v.nodes.find((n) => n.id === id);
      const value = node && node.online && node.p95 !== null && node.p95 !== undefined
        ? `${node.p95} ms（${fmt(node.latencyCount)} 筆）` : '無資料';
      return el('span', {}, el('i', { class: 'dot', style: `background:${colorFor(id)}` }), id, el('b', {}, value));
    }) : [el('span', {}, '等待節點回應…')]));
  }

  function renderGates(v) {
    const all = total(v.totals);
    const rows = [];
    let dividerShown = false;
    for (const gate of GATES) {
      if (gate.db && !dividerShown) {
        rows.push(el('div', { class: 'divider' }, '以下進入寫入交易（扣庫存＋建訂單）'));
        dividerShown = true;
      }
      const n = sum(v.totals, gate.outcomes);
      const pct = all ? (n / all) * 100 : 0;
      rows.push(el('div', { class: 'row' },
        el('div', { class: 'name' }, gate.label, gate.note ? el('small', {}, gate.note) : null),
        el('div', { class: 'bar' }, el('i', { class: `s-${gate.cat}`, style: `width:${pct}%` })),
        el('div', { class: 'num' }, fmt(n), el('small', {}, all ? `${pct.toFixed(1)}%` : '–'))));
    }
    rows.push(el('div', { class: 'row total' },
      el('div', { class: 'name' }, '搶票請求合計'), el('div', {}), el('div', { class: 'num' }, fmt(all))));
    $('gates').replaceChildren(...rows);
  }

  const TARGET_STATE = { healthy: '可服務', initial: '健康檢查中', draining: '移除中', unhealthy: '不健康', unused: '未使用' };

  function renderCluster(v) {
    const c = v.cluster;
    if (!c) {
      $('cluster').replaceChildren(el('p', { class: 'muted' }, '讀取 Auto Scaling 狀態中…'));
      return;
    }
    if (!c.available) {
      $('cluster').replaceChildren(el('p', { class: 'muted' }, `Auto Scaling：${c.reason}`));
      return;
    }
    const stat = (label, value, cls) => el('div', { class: `stat ${cls || ''}` }, el('b', {}, String(value)), el('span', {}, label));
    $('cluster').replaceChildren(
      el('div', { class: 'stats' },
        stat('目標台數', c.desiredCapacity),
        stat('InService', c.inService),
        stat('ALB 可服務', c.healthyTargets, c.healthyTargets < c.desiredCapacity ? 'warn' : 'good'),
        stat('上下限', `${c.minSize}～${c.maxSize}`)),
      el('div', { class: 'chips' }, c.instances.map((i) =>
        el('span', { class: `chip t-${i.targetState || 'none'}` },
          i.instanceId, ' · ', i.lifecycleState || '已離開群組', ' · ', TARGET_STATE[i.targetState] || '未註冊'))));
  }

  /** 「使用中／上限」，有人在等才附上等待數 */
  function usage(part) {
    if (!part || part.inUse === undefined && part.active === undefined) {
      return '-';
    }
    const inUse = part.inUse ?? part.active;
    const max = part.permits ?? part.max;
    return `${inUse}／${max}${part.waiting ? ` · 等待 ${part.waiting}` : ''}`;
  }

  function renderNodes(v) {
    const handledTotal = v.nodes.reduce((n, node) => n + node.handled, 0);
    const kv = (label, value) => el('div', { class: 'kv' }, el('span', {}, label), el('strong', {}, value));
    const cards = v.nodes.map((node) => {
      const share = handledTotal ? `（${((node.handled / handledTotal) * 100).toFixed(0)}%）` : '';
      return el('div', { class: node.online ? 'node' : 'node stale', style: `border-top:3px solid ${colorFor(node.id)}` },
        el('h3', {}, node.id),
        el('div', { class: 'state' }, node.online
          ? `回應中 · ${Math.max(0, Math.round((v.now - node.lastSeen) / 1000))} 秒前`
          : `超過 10 秒未回應（最後 ${clock(node.lastSeen)}）`),
        kv('預約許可', usage(node.admission)),
        kv('資料庫連線', usage(node.pool)),
        kv('處理中的使用者', fmt(node.usersInFlight)),
        kv('承接搶票請求', `${fmt(node.handled)}${share}`),
        kv('搶票 P95', node.p95 !== null && node.p95 !== undefined ? `${node.p95} ms` : '-'),
        kv('到期工作已釋放', fmt(node.released)),
        kv('版本', node.appVersion));
    });
    $('nodes').replaceChildren(...(cards.length ? cards : [el('p', { class: 'muted' }, '等待節點回應…')]));
    const online = v.nodes.filter((n) => n.online).length;
    const stale = v.nodes.length - online;
    $('nodes-note').textContent = `${online} 台回應中${stale ? `、${stale} 台無回應` : ''}`;
  }

  function renderPayments(v) {
    const target = $('payments');
    const r = v.report;
    if (!r) {
      target.replaceChildren(el('p', { class: 'muted' }, '等待對帳…'));
      return;
    }
    const p = r.payments;
    const released = v.nodes.reduce((n, node) => n + node.released, 0);
    const kv = (label, value, mustBeZero) => el('div', { class: 'kv' }, el('span', {}, label),
      el('strong', { class: mustBeZero ? (value === 0 ? 'good' : 'alert') : null }, fmt(value)));
    target.replaceChildren(
      kv('待付款', p.pending),
      kv('需退款（保留過期後才付款成功）', p.refundRequired),
      kv('已確認卻沒有成功付款（應為 0）', p.confirmedWithoutOneSucceeded, true),
      kv('付款成功但訂單未確認（應為 0）', p.succeededWithoutConfirmed, true),
      kv('已過期仍未釋放的保留（應為 0）', r.overdue, true),
      kv('到期工作已釋放（各節點自啟動起合計）', released),
      el('p', { class: 'muted source' }, `來源：資料庫對帳查詢（活動 #${r.eventId}）與各節點管理 API`));
  }

  function renderTimeline(v) {
    // 開賣、擴縮活動記的是實際發生時間，可能早於先寫入的事件，所以依時間排序
    const items = [...v.timeline].sort((a, b) => b.at - a.at).slice(0, 40).map((entry) =>
      el('li', { class: `t-${entry.kind}` }, el('time', {}, clock(entry.at)), el('span', {}, entry.text)));
    $('timeline').replaceChildren(...(items.length ? items : [el('li', { class: 't-info' }, el('span', {}, '尚無事件'))]));
  }

  // ---------- 即時模式的檢查 ----------
  function checkSaleOpen(now) {
    const event = selectedEvent();
    if (!event || saleOpenLogged.has(event.id)) {
      return;
    }
    const opensAt = Date.parse(event.saleStartAt);
    if (now >= opensAt) {
      saleOpenLogged.add(event.id);
      // 只記「看著它開賣」的活動；建立時就已開賣的活動（例如 sustained.js）沒有開賣這個時刻
      if (opensAt > (eventFirstSeen.get(event.id) ?? now)) {
        log(`活動 #${event.id} 開賣`, 'step', opensAt);
      }
    }
  }

  function checkStaleNodes(now) {
    for (const node of live.nodes.values()) {
      if (!isOnline(node, now) && !node.stale) {
        node.stale = true;
        log(`節點 ${node.id} 超過 10 秒沒有回應`, 'bad');
      }
    }
  }

  function render() {
    const now = Date.now();
    checkSaleOpen(now);
    checkStaleNodes(now);
    pushFrames(now);
    const v = replay ? replayView() : liveView(now);
    renderStatus(v);
    renderHero(v);
    renderResultsChart(v);
    renderLatencyChart(v);
    renderGates(v);
    renderCluster(v);
    renderNodes(v);
    renderPayments(v);
    renderTimeline(v);
  }

  // ---------- 紀錄與重播 ----------
  function showRecordMessage(text) {
    const target = $('record-message');
    target.textContent = text || '';
    target.hidden = !text;
  }

  function downloadRecord() {
    if (live.frames.length === 0) {
      showRecordMessage('還沒有可下載的紀錄，請稍候幾秒。');
      return;
    }
    showRecordMessage('');
    const record = {
      version: RECORD_VERSION,
      source: 'ticket-demo /demo.html',
      note: DATA_NOTE,
      startedAt: live.frames[0].t,
      endedAt: live.frames[live.frames.length - 1].t,
      frames: live.frames,
      timeline: live.timeline,
    };
    const blob = new Blob([JSON.stringify(record)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\..*/, '');
    const link = el('a', { href: url, download: `demo-record-${stamp}.json` });
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function isRecord(data) {
    return data && data.version === RECORD_VERSION && Array.isArray(data.frames) && data.frames.length > 0
      && Array.isArray(data.timeline) && data.frames.every((f) => typeof f.t === 'number' && Array.isArray(f.nodes));
  }

  async function loadRecord(file) {
    let data;
    try {
      data = JSON.parse(await file.text());
    } catch {
      showRecordMessage(`${file.name} 不是有效的 JSON 檔。`);
      return;
    }
    if (!isRecord(data)) {
      showRecordMessage(`${file.name} 不是展示控制台的紀錄檔（版本 ${RECORD_VERSION}）。`);
      return;
    }
    showRecordMessage('');
    stopPlayback();
    replay = { name: file.name, record: data, index: 0, playing: false, speed: Number($('replay-speed').value), timer: null };
    $('replay-bar').hidden = false;
    $('replay-slider').max = String(data.frames.length - 1);
    $('replay-slider').value = '0';
    $('replay-info').textContent = `${file.name} · 錄製 ${new Date(data.startedAt).toLocaleString('zh-TW', { hour12: false })}`
      + `～${clock(data.endedAt)} · ${data.note || ''}`;
    for (const id of ['event-select', 'follow-latest', 'reset']) {
      $(id).disabled = true;
    }
    render();
  }

  function stopPlayback() {
    if (replay && replay.timer) {
      clearInterval(replay.timer);
      replay.timer = null;
    }
    if (replay) {
      replay.playing = false;
    }
    $('replay-play').textContent = '播放';
  }

  function startPlayback() {
    if (replay.index >= replay.record.frames.length - 1) {
      replay.index = 0;
    }
    replay.playing = true;
    $('replay-play').textContent = '暫停';
    replay.timer = setInterval(() => {
      if (replay.index >= replay.record.frames.length - 1) {
        stopPlayback();
        return;
      }
      replay.index++;
      $('replay-slider').value = String(replay.index);
      render();
    }, 1000 / replay.speed);
  }

  function exitReplay() {
    stopPlayback();
    replay = null;
    $('replay-bar').hidden = true;
    $('record-file').value = '';
    for (const id of ['event-select', 'follow-latest', 'reset']) {
      $(id).disabled = false;
    }
    render();
  }

  // ---------- 操作 ----------
  function resetCounts(reason) {
    live.resetAt = Date.now();
    for (const node of live.nodes.values()) {
      node.baseline = { ...node.prev };
      node.carried = {};
    }
    log(reason, 'step');
    render();
  }

  $('reset').addEventListener('click', () => resetCounts('重新計數'));

  $('event-select').addEventListener('change', (e) => {
    $('follow-latest').checked = false;
    selectEvent(Number(e.target.value), '改看活動');
  });

  $('record-download').addEventListener('click', downloadRecord);
  $('record-file').addEventListener('change', (e) => {
    if (e.target.files.length) {
      loadRecord(e.target.files[0]);
    }
  });
  $('replay-play').addEventListener('click', () => (replay.playing ? stopPlayback() : startPlayback()));
  $('replay-speed').addEventListener('change', (e) => {
    replay.speed = Number(e.target.value);
    if (replay.playing) {
      stopPlayback();
      startPlayback();
    }
  });
  $('replay-slider').addEventListener('input', (e) => {
    replay.index = Number(e.target.value);
    render();
  });
  $('replay-exit').addEventListener('click', exitReplay);

  $('chart-legend').replaceChildren(...CATEGORIES.map((cat) =>
    el('span', {}, el('i', { class: `dot s-${cat.key}` }), cat.label)));

  for (const item of document.querySelectorAll('#steps li')) {
    item.tabIndex = 0;
    const choose = () => {
      if (replay) {
        return;
      }
      for (const other of document.querySelectorAll('#steps li')) {
        other.classList.toggle('current', other === item);
      }
      resetCounts(`展示步驟：${item.querySelector('b').textContent}`);
    };
    item.addEventListener('click', choose);
    item.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        choose();
      }
    });
  }

  // ---------- 輪詢 ----------
  function every(intervalMs, task) {
    (async () => {
      for (;;) {
        const started = Date.now();
        try {
          await task();
        } catch (error) {
          if (error.name !== 'NetworkError') {
            console.error(error);
          }
        }
        await App.sleep(Math.max(100, intervalMs - (Date.now() - started)));
      }
    })();
  }

  log('展示控制台開啟', 'info');
  every(EVENTS_POLL_MS, pollEvents);
  every(RUNTIME_POLL_MS, pollRuntime);
  every(RECONCILE_POLL_MS, pollReconcile);
  every(CLUSTER_POLL_MS, pollCluster);
  setInterval(render, 500);
  render();
})();
