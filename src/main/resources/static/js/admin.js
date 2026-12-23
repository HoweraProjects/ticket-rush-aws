// 管理頁（規格書第 6.1、8 節）：建立活動、對帳、批次建立帳號、需退款處理、節點狀態
(async () => {
  const { el } = App;
  await App.requireLogin({ requireAdmin: true });

  // ---------- 建立活動 ----------
  const eventForm = document.getElementById('event-form');
  const eventMessage = document.getElementById('event-message');
  const ticketRows = document.getElementById('ticket-rows');

  /** Date → datetime-local 的值（本機時間，到秒） */
  function toLocalInput(date) {
    const pad = (n) => String(n).padStart(2, '0');
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
      + `T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
  }

  function setSaleStart(secondsFromNow) {
    const start = new Date(Date.now() + secondsFromNow * 1000);
    eventForm.saleStartAt.value = toLocalInput(start);
    eventForm.saleEndAt.value = toLocalInput(new Date(start.getTime() + 24 * 3600 * 1000));
  }

  function addTicketRow(name = '', price = 1000, capacity = 100) {
    const row = el('div', { class: 'inline-fields ticket-row' },
      el('label', {}, '名稱', el('input', { name: 'ticketName', value: name, required: true, maxlength: '50' })),
      el('label', {}, '價格', el('input', { name: 'ticketPrice', type: 'number', min: '0', value: String(price), required: true })),
      el('label', {}, '數量', el('input', { name: 'ticketCapacity', type: 'number', min: '1', value: String(capacity), required: true })),
      el('button', {
        type: 'button',
        class: 'btn btn-quiet btn-small',
        onclick: () => {
          if (ticketRows.children.length > 1) {
            row.remove();
          }
        },
      }, '移除'));
    ticketRows.append(row);
  }

  eventForm.querySelectorAll('[data-start]').forEach((button) => {
    button.addEventListener('click', () => setSaleStart(Number(button.dataset.start)));
  });
  document.getElementById('add-ticket').addEventListener('click', () => addTicketRow());
  setSaleStart(60);
  addTicketRow('全票', 2800, 100);

  eventForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const ticketTypes = [...ticketRows.querySelectorAll('.ticket-row')].map((row) => ({
      name: row.querySelector('[name=ticketName]').value.trim(),
      price: Number(row.querySelector('[name=ticketPrice]').value),
      capacity: Number(row.querySelector('[name=ticketCapacity]').value),
    }));
    const body = {
      name: eventForm.name.value.trim(),
      venue: eventForm.venue.value.trim(),
      saleStartAt: new Date(eventForm.saleStartAt.value).toISOString(),
      saleEndAt: new Date(eventForm.saleEndAt.value).toISOString(),
      ticketTypes,
    };
    const res = await Api.post('/api/admin/events', body);
    if (res.status === 201) {
      eventMessage.replaceChildren();
      App.setMessage(eventMessage, `已建立活動 #${res.data.id}：`, 'ok');
      eventMessage.append(el('a', { href: `/event.html?id=${res.data.id}` }, '前往活動頁'));
      await loadEvents();
    } else {
      App.setMessage(eventMessage, App.errorMessage(res), 'bad');
    }
  });

  // ---------- 活動列表與對帳 ----------
  const eventList = document.getElementById('event-list');
  const reconciliation = document.getElementById('reconciliation');

  async function loadEvents() {
    const res = await Api.get('/api/admin/events');
    if (!res.ok) {
      eventList.replaceChildren(el('p', { class: 'message message-bad' }, App.errorMessage(res)));
      return;
    }
    if (res.data.length === 0) {
      eventList.replaceChildren(el('p', { class: 'muted' }, '還沒有活動。'));
      return;
    }
    eventList.replaceChildren(el('table', {},
      el('thead', {}, el('tr', {}, el('th', {}, '#'), el('th', {}, '名稱'), el('th', {}, '開賣'), el('th', {}, '狀態'), el('th', {}, ''))),
      el('tbody', {}, res.data.map((event) => el('tr', {},
        el('td', {}, String(event.id)),
        el('td', {}, el('a', { href: `/event.html?id=${event.id}` }, event.name)),
        el('td', {}, App.formatTime(event.saleStartAt)),
        el('td', {}, App.eventBadge(event.status)),
        el('td', {},
          el('button', { type: 'button', class: 'btn btn-quiet btn-small', onclick: () => reconcile(event.id) }, '對帳'),
          ' ',
          event.status === 'PUBLISHED'
            ? el('button', { type: 'button', class: 'btn btn-quiet btn-small', onclick: () => closeEvent(event) }, '結束販售')
            : null))))));
  }

  async function closeEvent(event) {
    if (!confirm(`確定結束「${event.name}」的販售？已取得的保留不受影響。`)) {
      return;
    }
    const res = await Api.post(`/api/admin/events/${event.id}/close`);
    if (!res.ok) {
      alert(App.errorMessage(res));
    }
    await loadEvents();
  }

  async function reconcile(eventId) {
    const res = await Api.get(`/api/admin/reconciliation?eventId=${eventId}`);
    if (!res.ok) {
      reconciliation.replaceChildren(el('p', { class: 'message message-bad' }, App.errorMessage(res)));
      return;
    }
    const report = res.data;
    const p = report.payments;
    reconciliation.replaceChildren(
      el('h3', {}, `活動 #${eventId} 對帳（${App.formatTime(report.checkedAt)}）`),
      el('p', { class: `message message-${report.ok ? 'ok' : 'bad'}` },
        report.ok ? '一致：沒有超賣、付款與訂單狀態相符、沒有到期積壓。' : '發現不一致，請檢查下表。'),
      el('table', {},
        el('thead', {}, el('tr', {}, ['票種', '容量', '可售', '保留中', '已確認', '差異', '到期積壓'].map((h) => el('th', {}, h)))),
        el('tbody', {}, report.ticketTypes.map((t) => el('tr', {},
          el('td', {}, `#${t.ticketTypeId}`), el('td', {}, String(t.capacity)), el('td', {}, String(t.available)),
          el('td', {}, String(t.held)), el('td', {}, String(t.confirmed)), el('td', {}, String(t.diff)),
          el('td', {}, String(t.overdueHeld)))))),
      el('p', { class: 'muted' },
        `付款：待付款 ${p.pending}、需退款 ${p.refundRequired}；`
        + `已確認卻沒有恰好一筆成功付款 ${p.confirmedWithoutOneSucceeded}、成功付款但訂單未確認 ${p.succeededWithoutConfirmed}`));
  }

  document.getElementById('reload-events').addEventListener('click', loadEvents);

  // ---------- 批次建立帳號 ----------
  const usersForm = document.getElementById('users-form');
  const usersMessage = document.getElementById('users-message');
  usersForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const res = await Api.post('/api/admin/users/bulk', {
      prefix: usersForm.prefix.value.trim(),
      count: Number(usersForm.count.value),
      password: usersForm.password.value,
    });
    if (res.ok) {
      const d = res.data;
      App.setMessage(usersMessage, `新建立 ${d.created} 個、略過已存在 ${d.skipped} 個（${d.firstUsername}～${d.lastUsername}）`, 'ok');
    } else {
      App.setMessage(usersMessage, App.errorMessage(res), 'bad');
    }
  });

  // ---------- 需退款 ----------
  const refunds = document.getElementById('refunds');

  async function loadRefunds() {
    const res = await Api.get('/api/admin/payments?status=REFUND_REQUIRED');
    if (!res.ok) {
      refunds.replaceChildren(el('p', { class: 'message message-bad' }, App.errorMessage(res)));
      return;
    }
    if (res.data.length === 0) {
      refunds.replaceChildren(el('p', { class: 'muted' }, '沒有需要退款的付款。'));
      return;
    }
    refunds.replaceChildren(el('table', {},
      el('thead', {}, el('tr', {}, ['付款', '訂單', '金額', '原因', '完成時間', ''].map((h) => el('th', {}, h)))),
      el('tbody', {}, res.data.map((p) => el('tr', {},
        el('td', {}, el('code', {}, p.id.substring(0, 8))),
        el('td', {}, el('a', { href: `/order.html?id=${p.orderId}` }, `#${p.orderId}`)),
        el('td', {}, App.formatMoney(p.amount, p.currency)),
        el('td', {}, p.statusReason || '-'),
        el('td', {}, App.formatTime(p.completedAt)),
        el('td', {}, el('button', {
          type: 'button',
          class: 'btn btn-small',
          onclick: async () => {
            const result = await Api.post(`/api/admin/payments/${p.id}/mark-refunded`);
            if (!result.ok) {
              alert(App.errorMessage(result));
            }
            await loadRefunds();
          },
        }, '標記已退款')))))));
  }

  document.getElementById('reload-refunds').addEventListener('click', loadRefunds);

  // ---------- 節點狀態 ----------
  const runtime = document.getElementById('runtime');

  async function loadRuntime() {
    const res = await Api.get('/api/admin/runtime');
    if (!res.ok) {
      runtime.replaceChildren(el('p', { class: 'message message-bad' }, App.errorMessage(res)));
      return;
    }
    const r = res.data;
    const results = Object.entries(r.reservationResults).filter(([, n]) => n > 0)
      .map(([k, n]) => `${k} ${n}`).join('、') || '尚無';
    const soldOut = Object.keys(r.soldOutCacheMillisLeft);
    runtime.replaceChildren(
      el('table', {}, el('tbody', {},
        el('tr', {}, el('th', {}, '節點'), el('td', {}, `${r.nodeId}（版本 ${r.appVersion}）`)),
        el('tr', {}, el('th', {}, '預約許可'), el('td', {}, `使用中 ${r.admission.inUse}／${r.admission.permits}，等待 ${r.admission.waiting}`)),
        el('tr', {}, el('th', {}, '連線池'), el('td', {},
          `使用中 ${r.connectionPool.active}／${r.connectionPool.max}，閒置 ${r.connectionPool.idle}，等待 ${r.connectionPool.waiting}`)),
        el('tr', {}, el('th', {}, '售完快取'), el('td', {}, soldOut.length ? soldOut.map((id) => `#${id}`).join('、') : '無')),
        el('tr', {}, el('th', {}, '搶票結果'), el('td', {}, results)),
        el('tr', {}, el('th', {}, '到期工作'), el('td', {},
          `${r.expiry.enabled ? '執行中' : '關閉'}，已釋放 ${r.expiry.released}，失敗 ${r.expiry.failedRuns}，上次 ${App.formatTime(r.expiry.lastRunAt)}`)))),
      el('details', {}, el('summary', {}, '原始資料'), el('pre', {}, JSON.stringify(r, null, 2))));
  }

  document.getElementById('reload-runtime').addEventListener('click', loadRuntime);

  await Promise.all([loadEvents(), loadRefunds(), loadRuntime()]);
})();
