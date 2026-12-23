// 活動列表（規格書第 8 節）
(async () => {
  const { el } = App;
  await App.requireLogin();
  const list = document.getElementById('events');
  const message = document.getElementById('message');

  const res = await Api.get('/api/events');
  if (!res.ok) {
    App.setMessage(message, App.errorMessage(res), 'bad');
    return;
  }
  if (res.data.length === 0) {
    App.setMessage(message, '目前沒有販售中的活動。');
    return;
  }
  const now = Date.now();
  list.replaceChildren(...res.data.map((event) => {
    const start = Date.parse(event.saleStartAt);
    const timing = now < start ? `開賣：${App.formatTime(event.saleStartAt)}` : '販售中';
    return el('div', { class: 'card' },
      el('h2', {}, event.name),
      el('p', { class: 'muted' }, event.venue || ''),
      el('p', {}, timing),
      el('p', { class: 'muted' }, `販售至 ${App.formatTime(event.saleEndAt)}`),
      el('a', { class: 'btn', href: `/event.html?id=${event.id}` }, '查看與搶票'));
  }));
})();
