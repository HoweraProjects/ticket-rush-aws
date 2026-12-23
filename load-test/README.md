# 壓測腳本（k6）

依規格書第 10.2、12.3、12.4 節。不用另外安裝 k6：`run-k6.sh` 用 Docker 的 `grafana/k6:2.3.0` 執行，結果寫到 `results/`（已排除在版本控制外）。

## 腳本

| 腳本 | 用途 | 主要參數（`-e KEY=VALUE`） |
|---|---|---|
| `setup-data.js` | 建立壓測帳號 `load0001`～（重複執行安全） | `USER_COUNT`（預設 2000） |
| `sustained.js` | 持續負載：80% 讀取、20% 搶票（每次新 key），容量給足 | `RATE`（20）、`DURATION`（5m）、`MODE`（`HOT` 單一票種／`SPREAD` 10 個票種）、`MAX_VUS` |
| `scarcity.js` | 稀缺競爭：所有 VU 同一時間起跑，429／503 用原 key 重試到有明確結果；結束時檢查保留數恰好等於 min(容量, VU 數) | `VUS`（300）、`CAPACITY`（100）、`START_DELAY_MS`（20000） |
| `spike.js` | 開賣尖峰：10 秒升到尖峰並在那一刻開賣、維持、30 秒降下；容量設在中途賣完 | `PEAK`（200）、`HOLD`（2m）、`CAPACITY`（2000）、`RESERVE_RATIO`（0.5） |
| `demo-last-ticket.js` | 展示：容量 1，50 人同時搶，印出得標者與節點 | `VUS`（50） |
| `demo-retry.js` | 展示：同一把 key 送 20 次只產生 1 筆訂單 | `SENDS`（20） |

每個情境腳本在 `setup()` 自己建立測試活動，所以每次 run 都從乾淨的庫存開始；`teardown()` 會呼叫對帳 API，對帳不一致時 checks 會失敗。

## 執行

```bash
cd load-test
export ADMIN_PASSWORD=...        # 管理者密碼
export USER_PASSWORD=...         # 壓測帳號共用密碼（至少 8 字元）
./run-k6.sh setup-data.js -e USER_COUNT=2000
./run-k6.sh sustained.js -e RATE=20 -e DURATION=5m -e MODE=HOT
./run-k6.sh scarcity.js -e VUS=300 -e CAPACITY=100
```

- 預設打 `http://host.docker.internal:8080`（容器裡連到本機的應用）；打 AWS 時設 `BASE_URL=https://你的網域`。
- VU 數不能超過建立的帳號數：每個 VU 用自己的帳號（第 n 個 VU 是 `load` + n）。
- 每個 VU 第一次 iteration 先登入（標記 `type=login`，不計入結果），之後每次 iteration 只送一個業務請求，所以 iteration 到達率就是業務請求率。
- 跑完會印出精簡摘要，並用 `tools/node-distribution.mjs` 統計各節點承接的請求數（需要 Node.js；也可以之後手動執行 `node tools/node-distribution.mjs results/raw-….json`）。
- 每次執行都在 `results/` 留下 `k6-….log`（k6 的終端輸出，含摘要與門檻）。打本機、且本機多節點環境（`compose.cluster.yaml`）在跑時，另存 `app-….log`：這段期間 app-a、app-b 的應用日誌，含每個請求一行的存取日誌；跑完會從中統計伺服器端看到的搶票結果（節點、狀態碼、結果代碼），可與 k6 從客戶端統計的結果對照。k6 沒通過門檻時也會存。
- 在 Linux（例如 AWS 上的壓測機）會同時每 5 秒記錄壓測機自己的 CPU 到 `results/host-….txt`，跑完列出最高值；超過 70% 表示這次結果可能受壓測機限制，報告要標註。
- 本機想用兩個節點演練，先用專案根目錄的 `compose.cluster.yaml` 啟動（見主 README「本機多節點演練」），k6 照常打 `localhost:8080`。

## 指標與門檻

| 指標 | 門檻 | 說明 |
|---|---|---|
| `http_req_duration{type:read}` | p(95) < 1000 ms | 業務讀取延遲（k6 端量測，含網路） |
| `reserve_held_duration` | p(95) < 2000 ms | 成功取得新保留（201）的延遲 |
| `technical_failures` | rate < 1% | 非預期 5xx、逾時、連線錯誤；分母是實際送出的業務請求 |
| `admission_rejects` | 只報告 | 429／503 `TEMPORARILY_BUSY` 的比例 |
| `reserve_result_*` | 只報告 | 搶票結果：held、replay、sold_out、not_on_sale、key_conflict、busy、error |
| `node_hits` | 只報告 | 各節點承接的請求數（tag `node`） |

## 本機驗證結果（2026-10-21，單一節點、筆電、Docker 內的 PostgreSQL）

| 腳本 | 參數 | 結果 |
|---|---|---|
| `sustained.js` | 20／秒、1 分鐘、HOT | 讀取 P95 20 ms、新保留 P95 28 ms、技術失敗 0%、249 筆保留，對帳一致 |
| `scarcity.js` | 300 人搶 100 張 | 恰好 100 筆保留、200 筆售完、0 錯誤；過程中 238 次被預約許可擋下（429）並用原 key 重試成功 |
| `spike.js` | 尖峰 50／秒、維持 20 秒、500 張 | 開賣前 127 次直接回「未開賣」；500 張全部賣出、之後 310 次「已售完」；0 錯誤 |
| `demo-retry.js` | 同一把 key 20 次 | 第一次 201、其餘 19 次回播，只有 1 筆訂單 |
| `demo-last-ticket.js` | 50 人搶 1 張 | 1 位得標、49 位售完 |

這些只是確認腳本與流程正確的本機數字，不能代表 AWS 上的效能；正式比較依規格書第 12.4 節在 AWS 上執行。
