// 共用的 API 呼叫：自動帶 CSRF token、可設定逾時（規格書第 6、8 節）
const Api = (() => {
  function readCookie(name) {
    const match = document.cookie.split('; ').find((c) => c.startsWith(name + '='));
    return match ? decodeURIComponent(match.substring(name.length + 1)) : null;
  }

  async function ensureCsrf() {
    if (!readCookie('XSRF-TOKEN')) {
      await fetch('/api/csrf', { credentials: 'same-origin' });
    }
  }

  /**
   * 回傳 { status, ok, data, headers }。網路錯誤或逾時會丟出例外（error.name === 'NetworkError'），
   * 呼叫端藉此判斷「結果不明」。
   */
  async function request(method, path, body, extraHeaders = {}, options = {}) {
    if (method !== 'GET') {
      await ensureCsrf();
    }
    const headers = { Accept: 'application/json', ...extraHeaders };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    const token = readCookie('XSRF-TOKEN');
    if (method !== 'GET' && token) {
      headers['X-XSRF-TOKEN'] = token;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), options.timeoutMs || 15000);
    let res;
    try {
      res = await fetch(path, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        credentials: 'same-origin',
        signal: controller.signal,
      });
    } catch (cause) {
      const error = new Error('網路錯誤或逾時');
      error.name = 'NetworkError';
      error.cause = cause;
      throw error;
    } finally {
      clearTimeout(timer);
    }
    const text = await res.text();
    let data = null;
    if (text) {
      try {
        data = JSON.parse(text);
      } catch {
        data = text;
      }
    }
    if (window.App && res.headers.get('X-Node-Id')) {
      window.App.showNode(res.headers.get('X-Node-Id'));
    }
    return { status: res.status, ok: res.ok, data, headers: res.headers };
  }

  return {
    get: (path, options) => request('GET', path, undefined, {}, options),
    post: (path, body, headers, options) => request('POST', path, body, headers, options),
  };
})();
