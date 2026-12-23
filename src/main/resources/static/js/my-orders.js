// 我的訂單：最新 20 筆（規格書第 8 節）
(async () => {
  const { el } = App;
  await App.requireLogin();
  const target = document.getElementById('orders');
  const message = document.getElementById('message');

  const res = await Api.get('/api/orders');
  if (!res.ok) {
    App.setMessage(message, App.errorMessage(res), 'bad');
    return;
  }
  if (res.data.length === 0) {
    target.replaceChildren(el('p', { class: 'muted' }, '還沒有訂單。'), el('a', { class: 'btn', href: '/events.html' }, '去搶票'));
    return;
  }
  target.replaceChildren(el('table', {},
    el('thead', {}, el('tr', {},
      el('th', {}, '訂單'), el('th', {}, '活動／票種'), el('th', {}, '金額'), el('th', {}, '狀態'), el('th', {}, '建立時間'))),
    el('tbody', {}, res.data.map((order) => el('tr', {},
      el('td', {}, el('a', { href: `/order.html?id=${order.id}` }, `#${order.id}`)),
      el('td', {}, `${order.eventName}／${order.ticketTypeName}`),
      el('td', {}, App.formatMoney(order.amount, order.currency)),
      el('td', {}, App.orderBadge(order.status)),
      el('td', {}, App.formatTime(order.createdAt)))))));
})();
