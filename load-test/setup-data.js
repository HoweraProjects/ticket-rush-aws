// 建立壓測用的購票帳號（規格書第 12.3 節）。重複執行安全：已存在的帳號會略過。
// 例：-e USER_COUNT=2000 -e USER_PREFIX=load -e USER_PASSWORD=... -e ADMIN_PASSWORD=...
// 各情境腳本會在自己的 setup() 建立測試活動，這裡只準備帳號。
import { adminSession, USER_PASSWORD, USER_PREFIX } from './lib/common.js';

const USER_COUNT = Number(__ENV.USER_COUNT || 2000);

export const options = {
  vus: 1,
  iterations: 1,
};

export default function () {
  if (!USER_PASSWORD) {
    throw new Error('請以 -e USER_PASSWORD=... 提供購票帳號共用密碼（至少 8 字元）');
  }
  const admin = adminSession();
  const res = admin.post('/api/admin/users/bulk', { prefix: USER_PREFIX, count: USER_COUNT, password: USER_PASSWORD });
  if (res.status !== 200) {
    throw new Error(`建立帳號失敗：${res.status} ${res.body}`);
  }
  console.log(`accounts: ${res.body}`);
}
