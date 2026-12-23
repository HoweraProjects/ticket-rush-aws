// 訂單頁（規格書第 7、8 節）：顯示目前狀態與保留期限倒數；付款後每秒輪詢，最多 15 秒。
// 倒數只是顯示，是否逾期一律以伺服器為準。
(async () => {
  const { el } = App;
  const POLL_INTERVAL_MS = 1000;
  const POLL_LIMIT_MS = 15000;

  await App.requireLogin();
  const orderId = App.param('id');
  if (!orderId) {
    location.href = '/my-orders.html';
    return;
  }
  const message = document.getElementById('message');
  let order = null;

  async function load() {
    const res = await Api.get(`/api/orders/${orderId}`);
    if (res.status === 404) {
      App.setMessage(message, '找不到這筆訂單。', 'bad');
      return null;
    }
    if (!res.ok) {
      App.setMessage(message, App.errorMessage(res), 'bad');
      return null;
    }
    order = res.data;
    render();
    return order;
  }

  function latestPayment() {
    return order.payments.length ? order.payments[order.payments.length - 1] : null;
  }

  function render() {
    document.getElementById('order-title').textContent = `訂單 #${order.id}`;
    document.getElementById('order-status').replaceChildren(App.orderBadge(order.status));
    document.getElementById('order-meta').textContent =
      `${order.eventName}／${order.ticketTypeName}／${App.formatMoney(order.amount, order.currency)}　建立於 ${App.formatTime(order.createdAt)}`;
    renderHold();
    renderActions();
    renderPayments();
  }

  function renderHold() {
    const target = document.getElementById('order-hold');
    if (order.status === 'HELD') {
      const left = Date.parse(order.expiresAt) - Date.now();
      target.replaceChildren(
        el('p', { class: 'muted' }, `請在 ${App.formatTime(order.expiresAt)} 前完成付款，剩餘`),
        el('div', { class: 'countdown' }, left > 0 ? App.formatCountdown(left) : '0:00'));
    } else if (order.status === 'CONFIRMED') {
      target.replaceChildren(el('p', {}, `已於 ${App.formatTime(order.confirmedAt)} 確認，票券已保留給你。`));
    } else {
      target.replaceChildren(el('p', {}, `保留已於 ${App.formatTime(order.expiredAt)} 過期，票券已釋出。`));
    }
  }

  function renderActions() {
    const target = document.getElementById('order-actions');
    if (order.status !== 'HELD') {
      target.replaceChildren(el('a', { class: 'btn btn-quiet', href: '/events.html' }, '回活動列表'));
      return;
    }
    const pending = latestPayment() && latestPayment().status === 'PENDING';
    target.replaceChildren(el('button', {
      type: 'button',
      class: 'btn btn-big',
      onclick: pay,
    }, pending ? '繼續付款' : '前往付款'));
  }

  function renderPayments() {
    const target = document.getElementById('payments');
    if (order.payments.length === 0) {
      target.replaceChildren(el('p', { class: 'muted' }, '尚無付款紀錄。'));
      return;
    }
    target.replaceChildren(el('table', {},
      el('thead', {}, el('tr', {}, el('th', {}, '付款編號'), el('th', {}, '狀態'), el('th', {}, '建立'), el('th', {}, '完成'))),
      el('tbody', {}, order.payments.map((p) => el('tr', {},
        el('td', {}, el('code', {}, p.id.substring(0, 8))),
        el('td', {}, App.paymentBadge(p.status), p.statusReason ? el('div', { class: 'muted' }, p.statusReason) : null),
        el('td', {}, App.formatTime(p.createdAt)),
        el('td', {}, App.formatTime(p.completedAt)))))));
  }

  async function pay(event) {
    event.target.disabled = true;
    const res = await Api.post(`/api/orders/${orderId}/payments`);
    if (res.ok) {
      location.href = res.data.payUrl;
      return;
    }
    App.setMessage(message, App.errorMessage(res), 'bad');
    await load();
  }

  function settled() {
    const payment = latestPayment();
    return order.status !== 'HELD' || (payment && payment.status !== 'PENDING');
  }

  function showResult() {
    const payment = latestPayment();
    if (order.status === 'CONFIRMED') {
      App.setMessage(message, '付款完成，票券已確認。', 'ok');
    } else if (payment && payment.status === 'REFUND_REQUIRED') {
      App.setMessage(message, '付款晚於保留期限，票券未保留，這筆款項將退款。', 'warn');
    } else if (payment && payment.status === 'FAILED') {
      App.setMessage(message, '付款失敗，保留期限內可以再付一次。', 'bad');
    } else if (order.status === 'EXPIRED') {
      App.setMessage(message, '保留已過期。', 'warn');
    }
  }

  async function pollPaymentResult() {
    App.setMessage(message, '正在等待金流通知付款結果…');
    const deadline = Date.now() + POLL_LIMIT_MS;
    while (Date.now() < deadline) {
      let loaded;
      try {
        loaded = await load();
      } catch {
        loaded = order; // 暫時連不上就沿用上次的資料，下一秒再問
      }
      if (!loaded) {
        return;
      }
      if (settled()) {
        showResult();
        return;
      }
      await App.sleep(POLL_INTERVAL_MS);
    }
    App.setMessage(message, '付款結果尚未回來，請稍後重新整理。', 'info');
  }

  if (!(await load())) {
    return;
  }
  if (App.param('paying') === '1') {
    history.replaceState(null, '', `/order.html?id=${orderId}`);
    await pollPaymentResult();
  }
  setInterval(() => {
    if (order && order.status === 'HELD') {
      renderHold();
    }
  }, 1000);
})();
