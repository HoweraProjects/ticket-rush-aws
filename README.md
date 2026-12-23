# ticket-demo

AWS 雲端搶票系統的應用程式。設計依據是上一層的《AWS雲端搶票系統_實作規格書.md》。

目前進度：

- **模組 1 完成**：專案骨架、建表、登入、管理者帳號、批次建立帳號、健康檢查、追蹤標頭。
- **模組 2 完成**：活動 API 與讀取快取、搶票交易、流量閘門（預約許可、每人進行中限制、售完快取）、故障注入、節點執行狀態。
- **模組 3 完成**：訂單查詢、建立付款、模擬金流與 webhook、到期釋放工作、對帳、需退款處理。
- **模組 4 完成**：前端頁面（登入、活動列表、活動詳情與搶票、訂單、模擬金流、我的訂單、管理），已在瀏覽器實際走完購票與付款。
- **模組 5 完成**：k6 壓測腳本（`load-test/`），用 Docker 的 k6 在本機跑過全部腳本，說明見 [load-test/README.md](load-test/README.md)。
- **模組 6 完成（尚未部署）**：Dockerfile、四個 CloudFormation 範本與部署／清除腳本（`infra/`），本機驗證過語法、映像與腳本流程，說明見 [infra/README.md](infra/README.md)。

## 頁面

| 頁面 | 說明 |
|---|---|
| `/login.html` | 登入；成功後回到原本要去的頁面，否則管理者到管理頁、購票者到活動列表 |
| `/events.html` | 販售中的活動 |
| `/event.html?id=` | 活動詳情、依伺服器時間校正的開賣倒數、搶票按鈕 |
| `/order.html?id=` | 訂單狀態、保留期限倒數、付款；付款後每秒查一次結果，最多 15 秒 |
| `/sim-pay.html?paymentId=` | 模擬金流頁（刻意做成另一個網站的樣子）；管理者多出測試選項 |
| `/my-orders.html` | 我的訂單 |
| `/admin.html` | 建立活動、活動列表與對帳、結束販售、批次建立帳號、需退款處理、節點狀態 |
| `/demo.html` | 展示控制台（管理者）：課堂展示時投影用，見下方說明 |

### 展示控制台

`/demo.html` 用系統的真實資料即時呈現專題特色，不使用模擬數據：

- **三個保證**：不超賣（每 3 秒以資料庫快照對帳）、流量擋在資料庫前（多少請求不必寫入資料庫就回答）、重送不重複扣票（回播次數，以及重送分散在幾個節點）。
- **每秒搶票結果**：成功保留、售完、請稍後重試（429／503，設計內）、不在販售時間、重送回播、系統錯誤分開畫。
- **搶票延遲 P95**：各節點伺服器端最近 10 秒的 P95，一個節點一條線。
- **流量閘門**：規格書第 3 節每一關回答了多少請求。
- **Auto Scaling 與節點**：目標台數、InService、ALB 可服務台數與每台執行個體的狀態（只在 AWS 上；本機顯示「沒有 Auto Scaling 資訊」）；ALB 分到每一台的請求數、許可與連線池使用量；超過 10 秒沒回應的節點變灰。
- **付款與到期、事件時間線、展示步驟**：時間線自動記下開賣、售完、節點加入或無回應、擴縮與健康檢查變化；點選步驟會同時「重新計數」；k6 腳本建立的新活動會自動切換過去。
- **紀錄與重播**：頁面開著就每秒記錄一筆狀態（最多 2 小時），「下載紀錄」存成 JSON，「載入紀錄重播」以 1／5／20 倍速重播，頂端標示「重播中」。

計數與延遲來自各節點記憶體，經 ALB 每次可能由不同節點回應，所以頁面依節點分開保存再加總。分鐘級的 ALB、RDS 指標仍看 CloudWatch 儀表板。

### 本機多節點演練

不上 AWS 也能用兩個節點加 nginx（代替 ALB）演練展示與節點故障：

```bash
infra/scripts/build-push.sh --local
ADMIN_INITIAL_PASSWORD=你的密碼 docker compose -f compose.cluster.yaml up -d
```

打開 <http://localhost:8080/demo.html>。`docker compose -f compose.cluster.yaml kill app-b` 模擬節點故障、`stop app-b` 模擬優雅關閉、`start app-b` 恢復；用完 `docker compose -f compose.cluster.yaml down -v`。k6 腳本照常執行（預設就打 `localhost:8080`）。

搶票按鈕依規格書第 8 節：同一個購買意圖的 `Idempotency-Key` 存在 `sessionStorage`；429 依 `Retry-After` 加隨機延遲自動重試最多 3 次；網路逾時（10 秒）顯示「正在確認」並用原 key 重試；拿到明確結果才換新 key。頁面只用 `textContent` 放資料，不用 `innerHTML`。

## 需要的工具

- Java 21
- Docker（本機資料庫與測試都用 `postgres:18` 容器）
- 不用另外安裝 Maven：專案內附 Maven Wrapper（`mvnw`／`mvnw.cmd`），第一次執行會自動下載 Maven 3.9.16。

## 本機執行

```bash
docker compose up -d
ADMIN_INITIAL_PASSWORD=change-me-123 ./mvnw spring-boot:run
```

Windows PowerShell：

```powershell
docker compose up -d
$env:ADMIN_INITIAL_PASSWORD = "change-me-123"; .\mvnw.cmd spring-boot:run
```

打開 <http://localhost:8080/>，以 `admin`／你設定的密碼登入。在管理頁建立活動（可按「立即開賣」）並批次建立購票帳號，再用購票帳號登入搶票與付款。第一次啟動時，資料庫沒有管理者才會建立 `admin`；之後改這個環境變數不會變更既有密碼。

用完後 `docker compose stop`；要清掉本機資料用 `docker compose down -v`。

## 測試

```bash
./mvnw test
```

需要 Docker 在執行中。測試會啟動一個 PostgreSQL 18 容器，全部走真正的 HTTP 與真正的資料庫：

| 測試類別 | 內容 |
|---|---|
| `SchemaMigrationTest`、`AdminBootstrapTest`、`AuthFlowTest` | 建表、管理者帳號、登入、CSRF、權限、登入鎖定 |
| `SessionAcrossNodesTest` | 同一個資料庫上啟動兩個節點，session 可以跨節點使用 |
| `EventApiTest` | 活動 API；C13 發布後無法修改容量 |
| `ReservationFlowTest` | C03（依序）、C04、C05、C06、C10，以及未開賣、已結束、售完快取、鎖逾時回 503、格式與角色 |
| `ReservationConcurrencyTest` | C01（50 人搶 1 張）、C02（300 個意圖搶 100 張）、C03（同 key 同時 20 次）、資料庫層的同 key 競爭 |
| `TrafficGateUnitTest` | 三道流量閘門的單元測試 |
| `PaymentFlowTest` | 建立付款、成功／失敗、逾期不可付款、我的訂單、需退款處理、對帳 API |
| `WebhookTest` | C09：重複事件、同付款換事件 ID、兩個事件同時到達不死鎖、金額不符、處理中途失敗後由金流重送；簽章檢查 |
| `WebhookDecisionTest` | 第 5.3 節判定表，含付款時間恰好等於期限的邊界 |
| `PaymentExpiryTest` | C07（多個到期工作同時執行、失敗批次回滾）、C08（付款與到期競爭） |
| `ExpiryAcrossNodesTest` | C07：兩個節點都開著自動到期工作，200 筆到期保留各只釋放一次 |
| `AccessControlTest` | C11：他人的訂單與付款、管理 API、模擬金流測試選項 |
| `FrontendPagesTest` | 各頁面與腳本不必登入就能取得、資料仍需登入；管理者活動列表 |
| `DemoConsoleApiTest` | 展示控制台的 API：本機叢集資訊（只限管理者）、runtime 的延遲統計 |
| `LatencyWindowTest`、`AwsClusterInfoSourceTest` | 延遲百分位數與時間視窗；把 AWS API 回應整理成叢集狀態（以 Mockito 模擬，不連 AWS） |

前端腳本可以用 `node --check src/main/resources/static/js/*.js` 檢查語法。

每個搶票與付款測試結束都會對帳（容量 − 可售 − 保留 − 已確認 = 0，並檢查付款與訂單狀態一致）。測試設定（`src/test/resources/application-test.yml`）把 BCrypt 強度降為 4、售完快取縮為 1 秒、關閉自動到期工作（改由測試呼叫）、縮短模擬金流重送間隔，並開啟故障注入。

## 環境變數

| 變數 | 預設 | 說明 |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/ticket` | 資料庫連線 |
| `DB_USERNAME`／`DB_PASSWORD` | `ticket`／`ticket` | 對應 `compose.yaml` |
| `ADMIN_INITIAL_PASSWORD` | 空 | 第一次建立 `admin` 用的密碼，至少 8 字元；空的就不建立 |
| `DEMO_NODE_ID` | 主機名稱 | 回應標頭 `X-Node-Id`；EC2 上用 instance ID |
| `APP_VERSION` | 專案版本 | 回應標頭 `X-App-Version` |
| `DEMO_WEBHOOK_SECRET` | `local-dev-webhook-secret` | 模擬金流 webhook 的 HMAC 金鑰；AWS 上一定要另外設定 |
| `DEMO_APP_BASE_URL` | 空 | 模擬金流送 webhook 的目標；空的就送到本節點自己的埠 |
| `SPRING_PROFILES_ACTIVE` | 空 | `aws`：信任 ALB 的 `X-Forwarded-*`、日誌改為 JSON；`demo`：保留期限 2 分鐘 |

## 映像

```bash
infra/scripts/build-push.sh --local     # 打包 jar 並建置 ticket-demo:local（本機平台；推送到 ECR 時才建 linux/amd64）
```

推送到 ECR 與部署見 [infra/README.md](infra/README.md)。

## 存取日誌

每個請求寫一行（logger `demo.ticket.access`，規格書第 10 節），請求處理完才寫：

```text
INFO [app-a,8ca1b7d1-…] … demo.ticket.access : POST /api/reservations 201 HELD 17.0ms user=3
INFO [app-b,c96c44ea-…] … demo.ticket.access : GET /api/admin/events 403 FORBIDDEN 3.8ms user=2
```

欄位依序是方法、路徑、狀態碼、結果代碼（錯誤回應的 `code`，有細分原因時接 `/reason`，例如 `TEMPORARILY_BUSY/ADMISSION`；搶票成功是 `HELD`／`REPLAY`；其他成功回應是 `-`）、伺服器端耗時、使用者 ID（未登入是 `-`）。方括號裡是節點與請求 ID。只記路徑，不記 query string、標頭與本文，所以不會出現密碼、session 或簽章。

`aws` profile 的 JSON 日誌另把 `method`、`path`、`status`、`durationMs`、`result`、`reason`、`userId` 放成獨立欄位，可以在 CloudWatch Logs Insights 直接篩選，例如 `filter path = "/api/reservations" | stats count() by nodeId, result`。不想要時設 `LOGGING_LEVEL_DEMO_TICKET_ACCESS=WARN` 關掉。

本機多節點環境用 `docker compose -f compose.cluster.yaml logs -f app-a app-b` 即時看；壓測時 `load-test/run-k6.sh` 會自動把那段期間的日誌存到 `load-test/results/app-….log`。

## 用 curl 登入

寫入類請求都要帶 CSRF token：先取得 `XSRF-TOKEN` cookie，再放進 `X-XSRF-TOKEN` 標頭。

```bash
curl -s -c jar.txt -b jar.txt http://localhost:8080/api/csrf
TOKEN=$(grep XSRF-TOKEN jar.txt | awk '{print $7}')
curl -s -c jar.txt -b jar.txt -H 'Content-Type: application/json' -H "X-XSRF-TOKEN: $TOKEN" \
     -d '{"username":"admin","password":"change-me-123"}' http://localhost:8080/api/login
curl -s -b jar.txt http://localhost:8080/api/me
```

## 目前的 API

| 方法與路徑 | 權限 | 說明 |
|---|---|---|
| `GET /health` | 公開 | 啟動完成回 `ok` |
| `GET /api/csrf` | 公開 | 取得 CSRF token |
| `POST /api/login` | 公開 | `{username, password}`；同一帳號在同一節點 1 分鐘內失敗 5 次，鎖 1 分鐘（429 `LOGIN_LOCKED`） |
| `POST /api/logout` | 登入 | 204 |
| `GET /api/me` | 登入 | 目前使用者 |
| `POST /api/admin/users/bulk` | 管理者 | `{prefix, count, password}`，建立 `prefix0001`～`prefixNNNN` |
| `GET /api/events` | 登入 | 已發布的活動（快取 10 秒） |
| `GET /api/events/{id}` | 登入 | 活動詳情、票種、參考剩餘量、`serverTime`（快取 1 秒） |
| `GET /api/admin/events` | 管理者 | 所有活動（含已結束），最新 50 筆 |
| `POST /api/admin/events` | 管理者 | 建立並發布活動：`{name, venue, saleStartAt, saleEndAt, ticketTypes:[{name, price, capacity}]}` |
| `POST /api/admin/events/{id}/close` | 管理者 | 結束販售 |
| `POST /api/reservations` | 購票者 | 標頭 `Idempotency-Key`；`{ticketTypeId}`。201 新取得保留、200 同 key 回播、409 售完／不在販售時間、422 key 衝突、429／503 稍後用原 key 重試 |
| `GET /api/admin/runtime` | 管理者 | 本節點的許可使用量、售完快取、連線池、搶票結果計數、到期工作狀態 |
| `GET /api/orders` | 登入 | 我的訂單，最新 20 筆 |
| `GET /api/orders/{id}` | 本人／管理者 | 訂單目前狀態與付款紀錄 |
| `POST /api/orders/{id}/payments` | 本人 | 建立付款；已有待付款就沿用（201 新建／200 沿用） |
| `GET /api/payments/{id}` | 本人／管理者 | 付款狀態 |
| `POST /sim-provider/payments/{id}/complete` | 本人 | 模擬金流：`{outcome: SUCCEEDED｜FAILED}`；管理者另可用 `delaySeconds`、`duplicateCount`、`extraEventWithNewId`、`tamperAmount` |
| `POST /api/payment-webhooks` | HMAC 簽章 | 金流回呼，標頭 `X-Sim-Signature` |
| `GET /api/admin/reconciliation?eventId=` | 管理者 | 對帳：每個票種的守恆、付款與訂單狀態一致性、到期積壓 |
| `GET /api/admin/payments?status=REFUND_REQUIRED` | 管理者 | 付款列表（預設需退款） |
| `POST /api/admin/payments/{id}/mark-refunded` | 管理者 | 需退款 → 已退款 |

到期工作預設每 5 秒在每個節點執行一次（`demo.expiry.*`），多個節點同時執行也安全。本機想快速看到到期釋放，可以加 `--demo.hold-duration=30s` 啟動。

搶票請求的處理順序與每道關卡的作用，見規格書第 3 節。

## 專案結構

```text
src/main/java/demo/ticket/
├── config/       設定、Security、節點資訊、SQL 例外翻譯
├── common/       錯誤格式、追蹤標頭 filter、故障注入
├── user/         登入、管理者啟動、批次建立帳號
├── event/        活動 API 與讀取快取
├── reservation/  搶票交易、預約許可、每人進行中限制、售完快取、結果計數
├── order/        訂單查詢
├── payment/      建立付款、webhook、模擬金流
├── expiry/       到期釋放工作
├── admin/        對帳、需退款處理、節點執行狀態
├── cluster/      展示控制台的 Auto Scaling 與 ALB 狀態（只在 AWS 上啟用）
└── health/       健康檢查
src/main/resources/
├── application.yml、application-aws.yml、application-demo.yml
├── db/migration/   V1（規格書第 4 節）、V2（Spring Session）
└── static/         各頁面 HTML、js/（api.js、common.js 與每頁一支）、css/
src/test/java/      Testcontainers 整合測試
load-test/          k6 壓測腳本、執行腳本 run-k6.sh、結果整理工具
Dockerfile          應用映像（只放建好的 jar）
compose.yaml        本機資料庫；compose.cluster.yaml 是本機多節點演練環境
infra/              CloudFormation 範本（cloudformation/）、部署與實驗腳本（scripts/）、架構圖（diagrams/）
```
