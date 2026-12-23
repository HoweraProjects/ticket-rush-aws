// 活動詳情與搶票（規格書第 3.2、6.2、8 節）
// 同一個購買意圖沿用同一把 Idempotency-Key（存在 sessionStorage）；429／503／網路逾時都用原 key 重試，
// 拿到明確結果（HELD、SOLD_OUT、NOT_ON_SALE、KEY_CONFLICT）才刪掉 key。
(async () => {
  const { el } = App;
  const MAX_BUSY_RETRIES = 3;
  const MAX_NETWORK_RETRIES = 5;
  const REQUEST_TIMEOUT_MS = 10000;

  await App.requireLogin();
  const eventId = App.param('id');
  if (!eventId) {
    location.href = '/events.html';
    return;
  }

  const message = document.getElementById('message');
  const container = document.getElementById('ticket-types');
  let event = null;
  let clockOffset = 0; // 伺服器時間 − 本機時間
  let lastSaleState = null;
  const states = new Map(); // ticketTypeId → { kind, text, attempt }

  const keyName = (ticketTypeId) => `reserve:${ticketTypeId}`;
  const serverNow = () => Date.now() + clockOffset;

  function saleState() {
    if (event.status === 'CLOSED' || serverNow() >= Date.parse(event.saleEndAt)) {
      return 'ended';
    }
    if (serverNow() < Date.parse(event.saleStartAt)) {
      return 'not-started';
    }
    return 'on-sale';
  }

  async function load() {
    const sentAt = Date.now();
    let res;
    try {
      res = await Api.get(`/api/events/${eventId}`);
    } catch {
      // 背景更新失敗就保留目前畫面；第一次載入失敗才提示
      if (!event) {
        App.setMessage(message, '連線失敗，請稍後重新整理頁面。', 'bad');
      }
      return false;
    }
    if (res.status === 404) {
      App.setMessage(message, '找不到這個活動。', 'bad');
      return false;
    }
    if (!res.ok) {
      App.setMessage(message, App.errorMessage(res), 'bad');
      return false;
    }
    // 以請求往返的中點估計伺服器時間，開賣倒數以伺服器為準
    clockOffset = Date.parse(res.data.serverTime) - (sentAt + Date.now()) / 2;
    event = res.data;
    renderEvent();
    renderTickets();
    return true;
  }

  function renderEvent() {
    document.title = `${event.name}｜搶票系統`;
    document.getElementById('event-name').textContent = event.name;
    document.getElementById('event-meta').textContent =
      `${event.venue || ''}　開賣 ${App.formatTime(event.saleStartAt)}　販售至 ${App.formatTime(event.saleEndAt)}`;
    renderSaleStatus();
  }

  function renderSaleStatus() {
    const target = document.getElementById('sale-status');
    const state = saleState();
    if (state === 'not-started') {
      target.replaceChildren(
        el('p', { class: 'muted' }, '距離開賣'),
        el('div', { class: 'countdown' }, App.formatCountdown(Date.parse(event.saleStartAt) - serverNow())));
    } else if (state === 'ended') {
      target.replaceChildren(App.eventBadge('CLOSED'), ' 販售已結束');
    } else {
      target.replaceChildren(App.eventBadge('PUBLISHED'));
    }
    if (state !== lastSaleState) {
      lastSaleState = state;
      renderTickets();
    }
  }

  function buttonFor(type) {
    const sale = saleState();
    const state = states.get(type.id) || { kind: 'idle' };
    const base = { type: 'button', class: 'btn btn-big' };
    if (sale === 'not-started') {
      return el('button', { ...base, disabled: true }, '尚未開賣');
    }
    if (sale === 'ended') {
      return el('button', { ...base, disabled: true }, '販售已結束');
    }
    switch (state.kind) {
      case 'sending':
        return el('button', { ...base, disabled: true }, '處理中…');
      case 'busy':
        return el('button', { ...base, disabled: true }, `目前人數過多，自動重試中（${state.attempt}／${MAX_BUSY_RETRIES}）`);
      case 'confirming':
        return el('button', { ...base, disabled: true }, '正在確認…');
      case 'sold-out':
      case 'error':
      case 'busy-gave-up':
        return el('button', { ...base, onclick: () => reserve(type) }, '再試一次');
      default:
        return el('button', { ...base, onclick: () => reserve(type) }, '搶票');
    }
  }

  function statusLine(type) {
    const state = states.get(type.id);
    if (!state || !state.text) {
      return null;
    }
    const kind = { 'sold-out': 'bad', error: 'bad', 'busy-gave-up': 'warn', busy: 'warn' }[state.kind] || 'info';
    return el('p', { class: `message message-${kind}` }, state.text);
  }

  let lastRenderKey = null;

  /** 內容沒變就不重建按鈕，避免定期更新剛好吃掉使用者的點擊。 */
  function renderTickets() {
    if (!event) {
      return;
    }
    const renderKey = JSON.stringify([saleState(), event.ticketTypes, [...states.entries()]]);
    if (renderKey === lastRenderKey) {
      return;
    }
    lastRenderKey = renderKey;
    container.replaceChildren(...event.ticketTypes.map((type) => el('div', { class: 'card ticket' },
      el('h2', {}, type.name),
      el('div', { class: 'price' }, App.formatMoney(type.price, type.currency)),
      el('div', { class: 'muted' },
        type.soldOut ? '目前顯示已售完（有人逾期未付款時可能釋出）' : `參考剩餘 ${type.availableApprox}／${type.capacity}`),
      buttonFor(type),
      statusLine(type))));
  }

  function setState(type, state) {
    states.set(type.id, state);
    renderTickets();
  }

  async function reserve(type) {
    let key = sessionStorage.getItem(keyName(type.id));
    if (!key) {
      key = App.newKey();
      sessionStorage.setItem(keyName(type.id), key);
    }
    let busyRetries = 0;
    let networkRetries = 0;
    setState(type, { kind: 'sending' });

    while (true) {
      let res;
      try {
        res = await Api.post('/api/reservations', { ticketTypeId: type.id },
          { 'Idempotency-Key': key }, { timeoutMs: REQUEST_TIMEOUT_MS });
      } catch {
        // 結果不明：伺服器可能已經保留成功，只能用原 key 再問一次
        if (networkRetries >= MAX_NETWORK_RETRIES) {
          setState(type, { kind: 'error', text: '連線不穩，請再按一次（會沿用同一筆請求，不會重複扣票）。' });
          return;
        }
        networkRetries += 1;
        setState(type, { kind: 'confirming', text: '連線逾時，正在用同一筆請求確認結果…' });
        await App.sleep(1000 + Math.random() * 1000);
        continue;
      }

      if (res.status === 201 || res.status === 200) {
        sessionStorage.removeItem(keyName(type.id));
        location.href = `/order.html?id=${res.data.orderId}`;
        return;
      }
      if (res.status === 401) {
        App.goLogin();
        return;
      }
      if (res.status === 429 || res.status === 503) {
        if (busyRetries >= MAX_BUSY_RETRIES) {
          setState(type, { kind: 'busy-gave-up', text: '目前人數過多，請稍後再試。' });
          return;
        }
        busyRetries += 1;
        setState(type, { kind: 'busy', attempt: busyRetries, text: '排隊人數過多，稍後自動重試…' });
        const retryAfter = Number(res.headers.get('Retry-After') || '1');
        await App.sleep(retryAfter * 1000 + Math.random() * 1000);
        continue;
      }

      const code = res.data && res.data.code;
      if (code === 'SOLD_OUT') {
        sessionStorage.removeItem(keyName(type.id));
        setState(type, { kind: 'sold-out', text: '已售完。之後若有人逾期未付款，票可能會釋出。' });
        return;
      }
      if (code === 'NOT_ON_SALE') {
        sessionStorage.removeItem(keyName(type.id));
        setState(type, { kind: 'idle' });
        await load();
        App.setMessage(message, res.data.reason === 'ENDED' ? '販售已結束。' : '尚未開賣。', 'warn');
        return;
      }
      if (code === 'KEY_CONFLICT') {
        sessionStorage.removeItem(keyName(type.id));
        setState(type, { kind: 'error', text: '請求內容衝突，請重新整理頁面後再試。' });
        return;
      }
      // 其他錯誤（例如 500）：提交結果不明，保留 key，再按一次會沿用同一筆請求
      setState(type, { kind: 'error', text: App.errorMessage(res, '發生錯誤，請再按一次（會沿用同一筆請求）。') });
      return;
    }
  }

  if (await load()) {
    setInterval(renderSaleStatus, 250);
    // 定期更新參考剩餘量（伺服器端快取 1 秒，不會打爆資料庫）
    setInterval(() => {
      const busy = [...states.values()].some((s) => ['sending', 'busy', 'confirming'].includes(s.kind));
      if (!busy) {
        load();
      }
    }, 5000);
  }
})();
