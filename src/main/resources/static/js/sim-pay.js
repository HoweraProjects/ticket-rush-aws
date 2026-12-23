// 模擬金流頁（規格書第 7 節）：按下按鈕後，金流稍後以 webhook 通知我方，再回到訂單頁等結果
(async () => {
  const { el } = App;
  const user = await App.requireLogin();
  const paymentId = App.param('paymentId');
  const message = document.getElementById('message');
  const actions = document.getElementById('actions');

  if (!paymentId) {
    App.setMessage(message, '缺少付款編號。', 'bad');
    return;
  }
  const res = await Api.get(`/api/payments/${paymentId}`);
  if (!res.ok) {
    App.setMessage(message, res.status === 404 ? '找不到這筆付款。' : App.errorMessage(res), 'bad');
    return;
  }
  const payment = res.data;
  const backUrl = `/order.html?id=${payment.orderId}`;

  document.getElementById('payment-info').replaceChildren(
    el('p', {}, '商店：搶票系統'),
    el('p', {}, `訂單編號：#${payment.orderId}`),
    el('p', { class: 'price' }, App.formatMoney(payment.amount, payment.currency)));

  if (payment.status !== 'PENDING') {
    App.setMessage(message, `這筆付款已完成（${App.PAYMENT_STATUS[payment.status] || payment.status}）。`, 'info');
    actions.replaceChildren(el('a', { class: 'btn btn-quiet', href: backUrl }, '回到訂單'));
    return;
  }

  const isAdmin = user.role === 'ADMIN';
  document.getElementById('test-options').hidden = !isAdmin;

  function options() {
    if (!isAdmin) {
      return {};
    }
    return {
      delaySeconds: Number(document.getElementById('opt-delay').value || 0),
      duplicateCount: Number(document.getElementById('opt-duplicates').value || 1),
      extraEventWithNewId: document.getElementById('opt-extra').checked,
      tamperAmount: document.getElementById('opt-tamper').checked,
    };
  }

  async function complete(outcome) {
    actions.querySelectorAll('button').forEach((b) => { b.disabled = true; });
    App.setMessage(message, '處理中…');
    const result = await Api.post(`/sim-provider/payments/${paymentId}/complete`, { outcome, ...options() });
    if (result.status === 202) {
      location.href = `${backUrl}&paying=1`;
      return;
    }
    App.setMessage(message, App.errorMessage(result), 'bad');
    actions.querySelectorAll('button').forEach((b) => { b.disabled = false; });
  }

  actions.replaceChildren(
    el('button', { type: 'button', class: 'btn btn-ok', onclick: () => complete('SUCCEEDED') }, '付款成功'),
    el('button', { type: 'button', class: 'btn btn-bad', onclick: () => complete('FAILED') }, '付款失敗'),
    el('a', { class: 'btn btn-quiet', href: backUrl }, '取消'));
})();
