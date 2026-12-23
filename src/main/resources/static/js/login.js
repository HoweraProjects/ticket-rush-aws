// 登入頁：成功後回到原本要去的頁面，否則管理者到管理頁、購票者到活動列表
(() => {
  const message = document.getElementById('message');

  function destination(role) {
    const next = App.param('next');
    if (next && next.startsWith('/') && !next.startsWith('//') && !next.startsWith('/login.html')) {
      return next;
    }
    return role === 'ADMIN' ? '/admin.html' : '/events.html';
  }

  Api.get('/api/me').then((res) => {
    if (res.ok) {
      location.href = destination(res.data.role);
    }
  });

  document.getElementById('login-form').addEventListener('submit', async (event) => {
    event.preventDefault();
    const form = new FormData(event.target);
    const button = event.target.querySelector('button');
    button.disabled = true;
    App.setMessage(message, '登入中…');
    try {
      const res = await Api.post('/api/login', {
        username: String(form.get('username')).trim(),
        password: form.get('password'),
      });
      if (res.ok) {
        location.href = destination(res.data.role);
        return;
      }
      App.setMessage(message, App.errorMessage(res, '登入失敗'), 'bad');
    } catch {
      App.setMessage(message, '連線失敗，請稍後再試', 'bad');
    }
    button.disabled = false;
  });
})();
