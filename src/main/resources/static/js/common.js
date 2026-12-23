// 各頁共用：登入檢查、導覽列、格式化、安全地建立 DOM（不用 innerHTML 塞資料）
const App = (() => {
  const ORDER_STATUS = { HELD: '保留中', CONFIRMED: '已確認', EXPIRED: '已過期' };
  const PAYMENT_STATUS = {
    PENDING: '待付款',
    SUCCEEDED: '付款成功',
    FAILED: '付款失敗',
    REFUND_REQUIRED: '需退款',
    REFUNDED: '已退款',
  };
  const EVENT_STATUS = { PUBLISHED: '販售中', CLOSED: '已結束' };

  let currentUser = null;

  /** el('a', { href: '/x', class: 'btn' }, '文字', childNode) */
  function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs)) {
      if (value === undefined || value === null || value === false) {
        continue;
      }
      if (key === 'class') {
        node.className = value;
      } else if (key.startsWith('on') && typeof value === 'function') {
        node.addEventListener(key.substring(2), value);
      } else if (value === true) {
        node.setAttribute(key, '');
      } else {
        node.setAttribute(key, value);
      }
    }
    for (const child of children.flat()) {
      if (child === null || child === undefined || child === false) {
        continue;
      }
      node.append(child instanceof Node ? child : document.createTextNode(String(child)));
    }
    return node;
  }

  function formatTime(iso) {
    if (!iso) {
      return '-';
    }
    return new Date(iso).toLocaleString('zh-TW', { hour12: false });
  }

  function formatMoney(amount, currency = 'TWD') {
    return (currency === 'TWD' ? 'NT$ ' : currency + ' ') + Number(amount).toLocaleString('zh-TW');
  }

  /** 剩餘毫秒數 → 「1:05:09」或「4:09」 */
  function formatCountdown(ms) {
    const total = Math.max(0, Math.ceil(ms / 1000));
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = String(total % 60).padStart(2, '0');
    return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${s}` : `${m}:${s}`;
  }

  function badge(text, kind) {
    return el('span', { class: `badge badge-${kind}` }, text);
  }

  function orderBadge(status) {
    return badge(ORDER_STATUS[status] || status, status.toLowerCase());
  }

  function paymentBadge(status) {
    return badge(PAYMENT_STATUS[status] || status, status.toLowerCase());
  }

  function eventBadge(status) {
    return badge(EVENT_STATUS[status] || status, status.toLowerCase());
  }

  function param(name) {
    return new URLSearchParams(location.search).get(name);
  }

  function errorMessage(res, fallback = '發生錯誤，請稍後再試') {
    return (res && res.data && res.data.message) || fallback;
  }

  function goLogin() {
    const next = encodeURIComponent(location.pathname + location.search);
    location.href = `/login.html?next=${next}`;
  }

  function showNode(nodeId) {
    const target = document.getElementById('node-id');
    if (target) {
      target.textContent = nodeId;
    }
  }

  function renderHeader() {
    const header = document.getElementById('app-header');
    if (!header) {
      return;
    }
    const links = [
      el('a', { href: '/events.html' }, '活動'),
      el('a', { href: '/my-orders.html' }, '我的訂單'),
    ];
    if (currentUser.role === 'ADMIN') {
      links.push(el('a', { href: '/admin.html' }, '管理'));
    }
    header.replaceChildren(
      el('div', { class: 'header-inner' },
        el('a', { href: '/events.html', class: 'brand' }, '搶票系統'),
        el('nav', {}, links),
        el('div', { class: 'header-user' },
          el('span', {}, currentUser.username),
          el('button', { type: 'button', class: 'btn btn-quiet', onclick: logout }, '登出'))));
  }

  async function logout() {
    await Api.post('/api/logout');
    location.href = '/login.html';
  }

  /** 每個需要登入的頁面先呼叫；未登入就轉到登入頁。requireAdmin 時非管理者轉回活動列表。 */
  async function requireLogin({ requireAdmin = false } = {}) {
    const res = await Api.get('/api/me');
    if (res.status === 401) {
      goLogin();
      return new Promise(() => {});
    }
    if (!res.ok) {
      throw new Error(errorMessage(res));
    }
    currentUser = res.data;
    if (requireAdmin && currentUser.role !== 'ADMIN') {
      location.href = '/events.html';
      return new Promise(() => {});
    }
    renderHeader();
    return currentUser;
  }

  function user() {
    return currentUser;
  }

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  /** Idempotency-Key：優先用 crypto.randomUUID()；非 HTTPS（例如限 IP 的 HTTP 測試）時改用 getRandomValues。 */
  function newKey() {
    if (window.crypto && typeof window.crypto.randomUUID === 'function') {
      return window.crypto.randomUUID();
    }
    const bytes = new Uint8Array(16);
    window.crypto.getRandomValues(bytes);
    return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  }

  function setMessage(target, text, kind = 'info') {
    target.className = `message message-${kind}`;
    target.textContent = text || '';
    target.hidden = !text;
  }

  /** 頁面沒有自行處理的連線失敗（例如初次載入時伺服器正在重啟），在頁面頂端提示一次。 */
  window.addEventListener('unhandledrejection', (event) => {
    if (!event.reason || event.reason.name !== 'NetworkError') {
      return;
    }
    event.preventDefault();
    const main = document.querySelector('main');
    if (!main || document.getElementById('global-message')) {
      return;
    }
    const banner = el('p', { id: 'global-message', class: 'message message-bad' }, '連線失敗，請稍後重新整理頁面。');
    main.prepend(banner);
  });

  return {
    el,
    formatTime,
    formatMoney,
    formatCountdown,
    orderBadge,
    paymentBadge,
    eventBadge,
    param,
    errorMessage,
    goLogin,
    showNode,
    requireLogin,
    user,
    sleep,
    newKey,
    setMessage,
    ORDER_STATUS,
    PAYMENT_STATUS,
  };
})();
window.App = App;
