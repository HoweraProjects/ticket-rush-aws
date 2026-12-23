# AWS 雲端搶票系統｜實作規格書

| 項目 | 內容 |
|---|---|
| 版本 | V1.0（2026-10-21） |
| 依據 | 《AWS雲端搶票系統_企劃案_V2_嚴謹審查_工作草稿.md》（R3）的目標、驗收與時程 |
| 定位 | 寫程式用的規格。實作細節以本文件為準；與企劃書不同處列在第 14 節 |
| 重點 | 課程主題是處理搶票流量，所以流量處理（第 3 節）寫得最細；資料與付款流程採一般通用做法 |
| SQL 驗證 | 2026-10-21 以 PostgreSQL 18.6（Docker 官方映像）實際執行第 4 節建表與第 5 節全部交易 SQL，並以兩個連線重現同一把 key 併發、最後一張票被同一把 key 拿走、鎖逾時、到期工作 SKIP LOCKED、付款與到期競爭；結果都與本規格描述一致，對帳差異為 0。之後寫模組 3 的整合測試時，另發現外鍵 KEY SHARE 鎖造成的死鎖，已把列鎖改為 `FOR NO KEY UPDATE`（見第 5 節） |

**已替你決定的重點**

- 技術：Java 21、Spring Boot 4.x、Maven、PostgreSQL 18、Spring JDBC、Flyway、Spring Security＋Spring Session JDBC、原生 HTML／JS 前端、k6、CloudFormation。
- 流量處理：讀取走短 TTL 快取；未開賣和已售完在進資料庫前就直接拒絕；每台節點用許可數限制同時進資料庫的預約請求，超過就回 429；前端用同一把 key 帶隨機延遲重試。
- 資料：訂單本身就是請求紀錄，只有「成功保留」才寫入資料庫；售完與未開賣不寫入。
- 付款：仿照常見的第三方金流流程：建立付款 → 模擬金流頁 → 金流回呼（webhook）→ 確認訂單；晚到的成功付款標成「需退款」，由管理者標記已退款。
- AWS：東京區域；應用節點 t3.small；資料庫 db.t4g.micro；ALB 與 ASG 1～3 台；三個 CloudFormation stack。

只有兩件事需要你決定（第 15 節）：課程條件與 AI 規定、預算與帳號／網域。其餘先照本文件做，實測後再調參數。

---

## 1. 範圍

**要做的（P0＋P1）**

- 購票者：登入、看活動、搶票（取得 10 分鐘保留）、模擬付款、查訂單。
- 管理者：建立活動、對帳、處理需退款的付款、查看節點執行狀態。
- 系統：到期自動釋放、流量控制、多節點部署、自動擴縮、壓測腳本。

**不做的**：真實金流、指定席、每人限購、退款金流、候位室、Redis、訊息佇列（延伸方向見第 3.5 節）。

**成功標準**沿用企劃書 §10：絕不超賣（對帳差異為 0）、重試不重複扣票、效能目標（業務 API P95 ≤ 1 秒；成功保留 P95 ≤ 2 秒；技術失敗率 < 1%）、確實觀察到擴出與回縮。

## 2. 系統總覽與技術選型

```text
瀏覽器／k6
   │ HTTPS
   ▼
ALB（兩個可用區）
   │ HTTP 8080
   ├── EC2 節點 1 ┐
   ├── EC2 節點 2 ┼── RDS PostgreSQL 18（私有子網路，單一權威）
   └── EC2 節點 3 ┘
每個節點：同一個 Docker 映像（Spring Boot），含網站、API、到期工作、模擬金流
```

| 項目 | 決定 | 理由 |
|---|---|---|
| 語言 | Java 21（Amazon Corretto 或 Temurin） | LTS，Spring Boot 4 支援 |
| 框架 | Spring Boot 4.1.1（2026-10-21 固定；連帶 Spring Security 7.1、Spring Session 4.1、Flyway 12.4、Testcontainers 2.0） | 目前的維護版本線 |
| 建置 | Maven 3.9.16，以專案內的 Maven Wrapper 固定 | 範例最多，AI 產生的設定最穩；不必另外安裝 |
| 資料存取 | Spring `JdbcClient`＋手寫 SQL | 扣庫存與受影響列數一目了然 |
| Schema | Flyway，`src/main/resources/db/migration` | 版本化 migration |
| 登入 | Spring Security（表單式 JSON 登入）＋Spring Session JDBC | session 存 DB，任何節點都能接手 |
| 密碼 | BCrypt（強度 10） | Spring Security 預設 |
| 快取 | Caffeine（每節點記憶體內） | 不另開 Redis |
| 前端 | 靜態 HTML＋CSS＋原生 JavaScript，放在 `src/main/resources/static` | 不需前端建置工具 |
| 測試 | JUnit 5＋Testcontainers（`postgres:18`） | 在真正的 PostgreSQL 上測併發 |
| 壓測 | k6，每次 iteration 只送一個 HTTP 請求 | iteration 到達率等於請求率 |
| 封裝 | Dockerfile，基底映像 `eclipse-temurin:21-jre` | 簡單、AI 好產生 |
| 映像倉庫 | Amazon ECR | 與 EC2 同區，用 IAM 權限拉取 |
| IaC | CloudFormation（YAML）＋bash 腳本 | 企劃書已定 |
| 指標 | Micrometer → CloudWatch（自訂指標控制在十來個） | 擴縮展示要看得到 |

## 3. 流量處理設計

### 3.1 搶票請求的處理順序

每個 `POST /api/reservations` 依序經過下列關卡；越便宜的檢查越早做，能不碰資料庫就不碰。

```text
① 格式與登入檢查 ............ 失敗回 400／401
② 尚未開賣？（節點快取的開賣時間）......... 是 → 409 NOT_ON_SALE，不碰 DB
③ 同一使用者在本節點已有進行中的搶票請求？ .. 是 → 429 TEMPORARILY_BUSY
④ 取得預約許可（每節點 8 個，最多等 100 ms）.. 失敗 → 429 TEMPORARILY_BUSY＋Retry-After: 1
⑤ 查同一把 key 是否已有訂單（索引讀取）...... 有 → 回播原結果（或 KEY_CONFLICT）
⑥ 販售已結束？ ............................. 是 → 409 NOT_ON_SALE
⑦ 本節點的售完快取仍有效？ ................. 是 → 409 SOLD_OUT，不寫 DB
⑧ 預約交易（條件扣量＋建立訂單）............ 201 HELD／409 SOLD_OUT（並設定售完快取）
```

第 ② 步可以早於第 ⑤ 步，是因為開賣前不可能已有任何保留，被拒絕的請求不可能是成功保留的重試。開賣時間在活動發布後不能修改。

第 ⑤ 步必須早於第 ⑦ 步。否則使用者已取得保留、只是沒收到回覆而重試時，會被售完快取誤判為「已售完」。

### 3.2 各層的作用與設定

| 層 | 目的 | 做法與預設值 | 觀察指標 |
|---|---|---|---|
| ALB＋ASG | 把請求分散到多台、依負載增減節點 | round robin；target tracking 用 `ALBRequestCountPerTarget` | ALB 請求數、健康 target 數、ASG InService |
| 讀取快取 | 80% 的讀取不打資料庫 | 活動列表 TTL 10 秒；活動詳情含參考剩餘量 TTL 1 秒 | 快取命中率、DB 查詢數 |
| 未開賣直接拒絕 | 開賣前的狂點不進 DB | 節點時間對照快取的開賣時間（EC2 預設以 Amazon Time Sync 校時） | `NOT_ON_SALE` 次數 |
| 售完快取 | 售完後的大量請求不寫 DB、不搶庫存列鎖 | 某票種被判定售完後，該節點 2 秒內直接回 `SOLD_OUT`；過期就再查一次 DB，讓到期釋放的票能重新賣出 | 快速售完次數相對 DB 售完次數 |
| 預約許可 | 限制同時進 DB 的預約數，超量就快速回 429，不讓請求在連線池排隊到逾時 | 每節點 8 個許可（連線池 10，留 2 給讀取、到期工作與付款）；等 100 ms | 429 次數、許可使用量 |
| 每人進行中限制 | 擋同一帳號的連點與腳本洗請求 | 同一使用者在同一節點最多 1 個進行中的搶票請求 | 429（原因 USER_IN_FLIGHT） |
| 短交易＋逾時 | 熱門票種的庫存列鎖越短越好；卡住就放棄 | 交易內 `lock_timeout = 2s`、`statement_timeout = 5s`；逾時回 503 TEMPORARILY_BUSY | 鎖等待時間、503 次數 |
| 連線預算 | 擴出節點不能把 DB 連線用光 | 每節點 Hikari 上限 10 × 最多 4 台（含替換時的過渡節點）＋管理 3 ≈ 43；部署後以 `SHOW max_connections` 確認 db.t4g.micro 的上限 | RDS DatabaseConnections |
| 前端重試 | 讓 429 和網路逾時不變成重複購買 | 同一把 key；429 依 Retry-After 加 0～1 秒隨機延遲，最多 3 次；網路逾時顯示「正在確認」並用原 key 重試 | 重試次數、回播次數 |
| 開賣前預先擴容 | 動態擴容來不及應付第一波 | 實驗時以排程把 min 提高到 3（第 12.4 節） | 開賣第一分鐘的 429 比例與延遲 |

### 3.3 回應分類

壓測統計與企劃書驗收都依這個分類，不把正常的售完算成系統故障。

| 類別 | HTTP 狀態與代碼 | 說明 |
|---|---|---|
| 成功 | 201 HELD、200 HELD（回播） | 取得保留 |
| 業務拒絕 | 409 SOLD_OUT、409 NOT_ON_SALE、422 KEY_CONFLICT | 系統正常運作的結果 |
| 准入拒絕 | 429 TEMPORARILY_BUSY、503 TEMPORARILY_BUSY | 流量控制或 DB 逾時，客戶端可用原 key 重試 |
| 技術失敗 | 其他 5xx、連線錯誤、逾時 | 計入技術失敗率 |

### 3.4 為什麼這樣能防超賣，又能承受流量

- **正確性只靠一處：**第 ⑧ 步的條件扣量在資料庫內判定，所有節點共用；前面幾層只做「提早拒絕」，從不「提早答應」。快取或許可數出錯，最多造成多拒絕或多查一次 DB，不會多賣。
- **流量主要被擋在 DB 外面：**開賣前的請求在第 ② 步結束；售完後的請求大多在第 ⑦ 步結束；尖峰時超過許可數的請求在第 ④ 步快速拿到 429。真正進入資料庫寫入路徑的，只有還可能買到票的請求。
- **剩下的瓶頸是熱門票種的那一列庫存：**同一票種的扣量會排隊。這是企劃書要量測與報告的現象，不靠增加 EC2 解決。

### 3.5 延伸方向（不在第一版）

時間有餘時擇一：把熱門票種的庫存拆成多列（分桶扣量）以降低單列鎖競爭；開賣前發放入場券的簡易候位室；以 Redis 做售完旗標，讓各節點共用。做任何一項都先量出基線，再比較差異。

## 4. 資料庫設計

`V1__schema.sql`：

```sql
CREATE TABLE app_user (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username      text        NOT NULL UNIQUE,
    password_hash text        NOT NULL,
    role          text        NOT NULL CHECK (role IN ('BUYER', 'ADMIN')),
    created_at    timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE event (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name          text        NOT NULL,
    venue         text        NOT NULL DEFAULT '',
    sale_start_at timestamptz NOT NULL,
    sale_end_at   timestamptz NOT NULL,
    status        text        NOT NULL CHECK (status IN ('PUBLISHED', 'CLOSED')),
    created_at    timestamptz NOT NULL DEFAULT now(),
    CHECK (sale_end_at > sale_start_at)
);

CREATE TABLE ticket_type (
    id           bigint  GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     bigint  NOT NULL REFERENCES event (id),
    name         text    NOT NULL,
    price_amount integer NOT NULL CHECK (price_amount >= 0),
    currency     char(3) NOT NULL DEFAULT 'TWD',
    UNIQUE (event_id, name)
);

CREATE TABLE inventory (
    ticket_type_id bigint      PRIMARY KEY REFERENCES ticket_type (id),
    capacity       integer     NOT NULL CHECK (capacity >= 0),
    available      integer     NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CHECK (available >= 0 AND available <= capacity)
);

-- 訂單就是搶票請求的紀錄：只有成功保留才會寫入
CREATE TABLE ticket_order (
    id             bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        bigint      NOT NULL REFERENCES app_user (id),
    request_key    text        NOT NULL,
    payload_hash   text        NOT NULL,
    ticket_type_id bigint      NOT NULL REFERENCES ticket_type (id),
    quantity       smallint    NOT NULL DEFAULT 1 CHECK (quantity = 1),
    amount         integer     NOT NULL,
    currency       char(3)     NOT NULL,
    status         text        NOT NULL CHECK (status IN ('HELD', 'CONFIRMED', 'EXPIRED')),
    expires_at     timestamptz NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    confirmed_at   timestamptz,
    expired_at     timestamptz,
    node_id        text        NOT NULL,
    UNIQUE (user_id, request_key),
    CHECK ((status = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
    CHECK ((status = 'EXPIRED') = (expired_at IS NOT NULL))
);
CREATE INDEX ticket_order_held_due ON ticket_order (expires_at) WHERE status = 'HELD';
CREATE INDEX ticket_order_by_user  ON ticket_order (user_id, id DESC);
CREATE INDEX ticket_order_by_type  ON ticket_order (ticket_type_id, status);

CREATE TABLE payment (
    id            uuid        PRIMARY KEY,
    order_id      bigint      NOT NULL REFERENCES ticket_order (id),
    amount        integer     NOT NULL,
    currency      char(3)     NOT NULL,
    status        text        NOT NULL CHECK (status IN
                  ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUND_REQUIRED', 'REFUNDED')),
    status_reason text,
    created_at    timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at  timestamptz
);
-- 一張訂單同時最多一筆待付款、最多一筆成功付款
CREATE UNIQUE INDEX payment_one_pending   ON payment (order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX payment_one_succeeded ON payment (order_id) WHERE status = 'SUCCEEDED';

CREATE TABLE payment_event (
    event_id    text        PRIMARY KEY,
    payment_id  uuid        NOT NULL REFERENCES payment (id),
    event_type  text        NOT NULL CHECK (event_type IN ('payment.succeeded', 'payment.failed')),
    amount      integer     NOT NULL,
    currency    char(3)     NOT NULL,
    outcome     text,       -- 交易提交前一定填入：APPLIED／LATE_REFUND_REQUIRED／IGNORED_NOT_PENDING／AMOUNT_MISMATCH
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    node_id     text        NOT NULL
);
```

`V2__spring_session.sql`：直接複製 Spring Session JDBC 套件內附的 `schema-postgresql.sql`。

**資料規則**

- 金額一律為整數新台幣（`TWD`），不用小數。
- 時間一律 `timestamptz`，API 以含時區的 ISO-8601 字串輸出。
- 活動發布後，票種、價格、容量、開賣時間都不能修改（不提供修改 API）。每次測試建立一個新活動，不做「重置庫存」。
- 第一個管理者帳號在應用啟動時建立：若資料庫沒有 ADMIN，就以環境變數 `ADMIN_INITIAL_PASSWORD` 建立 `admin`。
- 訂單編號會跳號：回滾的搶票交易也會用掉一個 identity 值。這是正常現象，對帳一律用第 5.5 節的計數，不用編號是否連續判斷。

## 5. 核心交易流程

所有交易都用 PostgreSQL 預設的 `READ COMMITTED`。

**鎖順序規則：**鎖既有資料時，一律依「訂單 → 付款 → 庫存」的順序，多列時依 id 由小到大；所有修改付款的交易（包括管理者標記已退款）都先鎖訂單。搶票交易只鎖一列庫存並插入新訂單，不鎖既有訂單，所以不違反這個規則。依此安排，下列流程彼此不會形成死鎖；萬一遇到死鎖或鎖逾時，整筆交易回滾，回 503 讓客戶端重試。

**列鎖一律用 `FOR NO KEY UPDATE`，不用 `FOR UPDATE`：**寫入 `payment` 或 `payment_event` 時，外鍵會自動對被參照的訂單或付款列加 `KEY SHARE` 鎖，而 `FOR UPDATE` 會和它衝突。實作時就發生過：同一筆付款的兩個不同事件同時到達，事件 B 寫入事件後（已對付款列持有 KEY SHARE）在等訂單鎖；事件 A 拿著訂單鎖，要對付款列加 `FOR UPDATE`，被 B 擋住，兩邊互等，PostgreSQL 判定死鎖。`FOR NO KEY UPDATE` 彼此仍然互斥，但不和外鍵的 KEY SHARE 衝突；我們從不修改主鍵，所以用它就夠。第 5.2～5.4 節的 SQL 都已照此修正，並有測試固定重現這個情境。

### 5.1 搶票（第 3.1 節第 ⑤～⑧ 步）

`payload_hash = sha256("ticketTypeId=" + ticketTypeId + ";quantity=1")`

**第 ⑤ 步：查同一把 key（交易外的單筆查詢）**

```sql
SELECT id, payload_hash, status, expires_at
FROM ticket_order
WHERE user_id = :userId AND request_key = :key;
```

找到時：`payload_hash` 相同就回 200 回播（附目前狀態）；不同就回 422 KEY_CONFLICT。

**第 ⑧ 步：預約交易**

```sql
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '5s';

UPDATE inventory
SET available = available - 1, updated_at = now()
WHERE ticket_type_id = :ticketTypeId AND available >= 1
RETURNING available;
-- 0 列：ROLLBACK；設定售完快取；再查一次同一把 key（同第 ⑤ 步），
-- 有訂單就回播，沒有才回 409 SOLD_OUT

INSERT INTO ticket_order (user_id, request_key, payload_hash, ticket_type_id,
                          amount, currency, status, expires_at, node_id)
VALUES (:userId, :key, :payloadHash, :ticketTypeId,
        :price, :currency, 'HELD',
        clock_timestamp() + make_interval(secs => :holdSeconds), :nodeId)
ON CONFLICT (user_id, request_key) DO NOTHING
RETURNING id, expires_at;
-- 0 列（同一把 key 的併發請求已先提交）：ROLLBACK（扣量一併撤銷），
-- 再以新的查詢讀出既有訂單，回播或回 KEY_CONFLICT

COMMIT;
-- 若 UPDATE 回傳的 available = 0，設定售完快取（本筆剛賣掉最後一張）
-- 回 201 HELD
```

- 價格取自快取中的票種資料（發布後不變），當作訂單的金額快照。
- 交易整體時限 5 秒（Spring 交易 timeout，各敘述的剩餘時間會自動縮短）；前端等 10 秒才判定逾時。所以客戶端用原 key 重試時，原請求一定已經提交或回滾，第 ⑤ 步不會漏看。
- 售完路徑多查一次同一把 key，是為了涵蓋「同一把 key 的另一個請求剛好拿走最後一張」的情況，避免已取得保留的使用者看到「已售完」。
- 只有提交成功後才回 201。提交結果不明（例如連線在 COMMIT 時中斷）時回 503，客戶端用原 key 重試，第 ⑤ 步會查到已提交的訂單。
- 售完與未開賣不寫入資料庫。這類回覆沒有造成任何資料變更，所以同一把 key 之後重試可以重新判斷；若期間有票被釋放，重試可能成功，不會重複扣票。

### 5.2 建立付款

```sql
BEGIN;
SELECT user_id, status, expires_at, amount, currency
FROM ticket_order WHERE id = :orderId FOR NO KEY UPDATE;
-- 不是本人：404；status <> 'HELD'：409 ORDER_NOT_PAYABLE
SELECT clock_timestamp();      -- 取鎖後另取判定時間
-- 判定時間 >= expires_at：409 ORDER_EXPIRED

INSERT INTO payment (id, order_id, amount, currency, status)
VALUES (:newUuid, :orderId, :amount, :currency, 'PENDING')
ON CONFLICT (order_id) WHERE status = 'PENDING' DO NOTHING
RETURNING id;
-- 0 列：已有待付款，查出並回傳那一筆
COMMIT;
```

### 5.3 處理金流回呼（webhook）

```sql
-- 先驗證 HMAC 簽章；不符回 401
SELECT order_id, amount, currency FROM payment WHERE id = :paymentId;
-- 找不到：回 400

BEGIN;
INSERT INTO payment_event (event_id, payment_id, event_type, amount, currency, node_id)
VALUES (:eventId, :paymentId, :type, :amount, :currency, :nodeId)
ON CONFLICT (event_id) DO NOTHING
RETURNING event_id;
-- 0 列：重複事件，COMMIT 後回 200 {"result":"DUPLICATE"}

SELECT status, expires_at FROM ticket_order WHERE id = :orderId FOR NO KEY UPDATE;
SELECT status, amount, currency FROM payment WHERE id = :paymentId FOR NO KEY UPDATE;
SELECT clock_timestamp();      -- decision_time
```

依序判定，並更新 `payment_event.outcome`：

| 條件 | 付款 | 訂單 | outcome |
|---|---|---|---|
| 付款已不是 PENDING | 不變 | 不變 | IGNORED_NOT_PENDING |
| 事件金額或幣別與付款不符 | FAILED（reason AMOUNT_MISMATCH） | 不變 | AMOUNT_MISMATCH |
| `payment.failed` | FAILED | 不變（期限內可再付一次） | APPLIED |
| `payment.succeeded`，訂單 HELD 且 decision_time < expires_at | SUCCEEDED | CONFIRMED，confirmed_at = decision_time | APPLIED |
| `payment.succeeded`，訂單已 EXPIRED 或 decision_time >= expires_at | REFUND_REQUIRED（reason ORDER_EXPIRED） | 不變（逾期但尚未被到期工作處理時，維持 HELD，交給到期工作） | LATE_REFUND_REQUIRED |

最後 `COMMIT`，回 200。同一筆付款換新的事件 ID 重送時，因為付款已不是 PENDING，結果就是 IGNORED_NOT_PENDING，不會重複確認。

### 5.4 到期釋放

每個節點每 5 秒執行一次；多節點同時執行也安全。

```sql
BEGIN;
WITH due AS (
    SELECT id
    FROM ticket_order
    WHERE status = 'HELD' AND expires_at <= clock_timestamp()
    ORDER BY expires_at
    LIMIT 50
    FOR NO KEY UPDATE SKIP LOCKED
)
UPDATE ticket_order o
SET status = 'EXPIRED', expired_at = clock_timestamp()
FROM due
WHERE o.id = due.id
RETURNING o.ticket_type_id;

-- 應用程式依 ticket_type_id 分組計數，由小到大逐一：
UPDATE inventory
SET available = available + :count, updated_at = now()
WHERE ticket_type_id = :ticketTypeId;
COMMIT;
-- 這批滿 50 筆就立即再跑一批
```

`CHECK (available <= capacity)` 會擋住任何重複回補的錯誤。訂單過期時，對應的 PENDING 付款維持原狀；之後若成功，依第 5.3 節標成 REFUND_REQUIRED。

### 5.5 對帳

在 `REPEATABLE READ READ ONLY` 交易中執行，取得一致快照：

```sql
SELECT i.ticket_type_id, i.capacity, i.available,
       count(o.id) FILTER (WHERE o.status = 'HELD')      AS held,
       count(o.id) FILTER (WHERE o.status = 'CONFIRMED') AS confirmed,
       count(o.id) FILTER (WHERE o.status = 'HELD'
                           AND o.expires_at < clock_timestamp() - interval '60 seconds') AS overdue_held
FROM inventory i
JOIN ticket_type t ON t.id = i.ticket_type_id
LEFT JOIN ticket_order o ON o.ticket_type_id = i.ticket_type_id
WHERE t.event_id = :eventId
GROUP BY i.ticket_type_id, i.capacity, i.available;
```

檢查項目：

1. `capacity − available − held − confirmed = 0`（每個票種）。
2. CONFIRMED 訂單都恰好有一筆 SUCCEEDED 付款；SUCCEEDED 付款對應的訂單都是 CONFIRMED。
3. `overdue_held` 應為 0；不為 0 代表到期工作積壓（企劃書要求 60 秒內回收）。
4. 列出 REFUND_REQUIRED 付款筆數。

## 6. API 規格

**共通規則**

- JSON、欄位用 camelCase；時間為含時區的 ISO-8601；金額為整數。
- 每個回應帶 `X-Request-Id`、`X-Node-Id`、`X-App-Version` 標頭。
- 錯誤回應格式：`{"code":"SOLD_OUT","message":"已售完","requestId":"…","nodeId":"…"}`。
- 登入後以 `SESSION` cookie 識別。寫入類請求要帶 CSRF token：用 Spring Security 的 SPA 模式設定，token 放在 `XSRF-TOKEN` cookie，前端與 k6 以 `X-XSRF-TOKEN` 標頭送回；細節依所選版本的官方文件。webhook 端點不檢查 CSRF，改驗 HMAC 簽章。
- 讀不到別人的資源一律回 404，不透露是否存在。

### 6.1 端點

| 方法與路徑 | 權限 | 說明 |
|---|---|---|
| `GET /api/csrf` | 公開 | `{headerName, token}`，同時寫出 `XSRF-TOKEN` cookie；前端與 k6 在第一次寫入前呼叫 |
| `POST /api/login` | 公開 | `{username, password}` → 200 `{userId, username, role}`；失敗 401 INVALID_CREDENTIALS；同一帳號每節點每分鐘失敗 5 次後暫鎖 1 分鐘，期間回 429 LOGIN_LOCKED＋`Retry-After` |
| `POST /api/logout` | 登入 | 204 |
| `GET /api/me` | 登入 | 目前使用者 |
| `GET /api/events` | 登入 | 已發布的活動列表（快取 10 秒） |
| `GET /api/events/{id}` | 登入 | 活動詳情、票種、`availableApprox`、`soldOut`、`serverTime`（快取 1 秒，`serverTime` 每次即時） |
| `POST /api/reservations` | 購票者 | 標頭 `Idempotency-Key`（16～64 字元，`[A-Za-z0-9_-]`）；本體 `{ticketTypeId}`。回應見第 6.2 節 |
| `GET /api/orders` | 購票者 | 我的訂單，最新 20 筆 |
| `GET /api/orders/{id}` | 本人／管理者 | 訂單目前狀態與付款列表 |
| `POST /api/orders/{id}/payments` | 本人 | 建立付款（第 5.2 節）→ 201 新建／200 沿用既有；`{paymentId, status, amount, currency, payUrl}` |
| `GET /api/payments/{id}` | 本人／管理者 | 付款狀態 |
| `POST /sim-provider/payments/{id}/complete` | 本人；測試選項限管理者 | 模擬金流完成付款（第 7 節）→ 202 |
| `POST /api/payment-webhooks` | HMAC 簽章 | 金流回呼（第 5.3 節）→ 200 `{result: APPLIED / DUPLICATE / IGNORED / …}` |
| `POST /api/admin/users/bulk` | 管理者 | `{prefix, count, password}` 批次建立購票者（同一密碼只算一次雜湊） |
| `GET /api/admin/events` | 管理者 | 管理頁用：所有活動（含已結束），最新 50 筆，不經快取 |
| `POST /api/admin/events` | 管理者 | `{name, venue, saleStartAt, saleEndAt, ticketTypes:[{name, price, capacity}]}` → 建立並發布 |
| `POST /api/admin/events/{id}/close` | 管理者 | 結束販售 |
| `GET /api/admin/reconciliation?eventId=` | 管理者 | 對帳結果（第 5.5 節） |
| `GET /api/admin/payments?status=REFUND_REQUIRED` | 管理者 | 需退款列表 |
| `POST /api/admin/payments/{id}/mark-refunded` | 管理者 | REFUND_REQUIRED → REFUNDED |
| `GET /api/admin/runtime` | 管理者 | 本節點的 nodeId、版本、連線池、許可使用量、售完快取內容、搶票結果計數、到期工作，以及最近 10 秒的伺服器端耗時（`latency.reservation`、`latency.read` 的 count、p50、p95、p99、max，毫秒） |
| `GET /api/admin/cluster` | 管理者 | Auto Scaling 的 min／desired／max、各執行個體的生命週期與 ALB 健康狀態、最近的擴縮活動；每節點快取 5 秒。本機（未開啟 `demo.aws.cluster-info-enabled`）回 `available=false` |
| `GET /health` | 公開 | 應用啟動完成就回 200 `ok`；不檢查 DB，避免 DB 故障時 ALB 把所有節點都判定為不健康 |

### 6.2 搶票回應

| 狀況 | HTTP | 本體 |
|---|---|---|
| 新取得保留 | 201 | `{"result":"HELD","orderId":123,"expiresAt":"…","replayed":false}` |
| 同 key 重試、內容相同 | 200 | `{"result":"HELD","orderId":123,"expiresAt":"…","orderStatus":"EXPIRED","replayed":true}` |
| 已售完 | 409 | `{"code":"SOLD_OUT"}` |
| 未開賣／已結束 | 409 | `{"code":"NOT_ON_SALE","reason":"NOT_STARTED"}`（或 `ENDED`） |
| 同 key、內容不同 | 422 | `{"code":"KEY_CONFLICT"}` |
| 流量控制 | 429 | `{"code":"TEMPORARILY_BUSY","reason":"ADMISSION"}`（或 `USER_IN_FLIGHT`）＋`Retry-After: 1` |
| DB 鎖逾時、提交結果不明 | 503 | `{"code":"TEMPORARILY_BUSY","reason":"DB_TIMEOUT"}` |
| 格式錯誤 | 400 | `{"code":"VALIDATION_ERROR"}` |

**錯誤代碼一覽：**VALIDATION_ERROR（400）、UNAUTHENTICATED（401，未登入）、INVALID_CREDENTIALS（401）、BAD_SIGNATURE（401）、FORBIDDEN（403）、CSRF_INVALID（403）、NOT_FOUND（404）、SOLD_OUT／NOT_ON_SALE／ORDER_EXPIRED／ORDER_NOT_PAYABLE／PAYMENT_NOT_PENDING／PAYMENT_NOT_REFUNDABLE（409）、KEY_CONFLICT（422）、LOGIN_LOCKED（429）、TEMPORARILY_BUSY（429／503）、INTERNAL_ERROR（500）。

## 7. 模擬付款資料流

仿照常見第三方金流：我方建立付款，使用者在「金流頁」付款，金流以 webhook 通知我方，我方以 webhook 為準更新訂單。模擬金流放在同一個應用的 `/sim-provider/**` 路徑。

```text
購票者          前端           我方 API                  模擬金流（同應用）
  │ 點「付款」    │                │                           │
  │──────────────▶│ POST /api/orders/{id}/payments             │
  │               │───────────────▶│ 建立 PENDING 付款          │
  │               │◀───────────────│ payUrl                    │
  │               │ 開啟 sim-pay.html?paymentId=…              │
  │ 選「付款成功」│─────────────────────────────────────────────▶│ POST /sim-provider/payments/{id}/complete
  │               │                │                           │ 202；排入送出佇列
  │               │                │◀──────────────────────────│ POST /api/payment-webhooks（HMAC 簽章）
  │               │                │ 第 5.3 節交易：確認訂單    │   經 ALB 送出，可能落在任一節點
  │               │ 每秒輪詢 GET /api/orders/{id}，最多 15 秒   │
  │◀──────────────│ 顯示「付款完成」或「付款失敗／逾期」        │
```

**模擬金流的行為**

- 事件內容：`{eventId:"evt_<uuid>", type:"payment.succeeded" 或 "payment.failed", paymentId, amount, currency, createdAt}`。
- 簽章：`X-Sim-Signature = hex(HMAC-SHA256(webhookSecret, 原始本體))`。
- 送出：由該節點的排程執行緒延遲後送到 `APP_BASE_URL/api/payment-webhooks`。非 2xx 時在 2、5、10 秒後重送，最多 3 次。送出佇列放在記憶體，節點在送出前停機則該事件遺失；這是模擬限制，使用者可以再付一次。
- 購票者只能對自己的付款選「成功」或「失敗」。管理者另有測試選項：

| 測試選項 | 作用 | 對應驗收 |
|---|---|---|
| `delaySeconds` | 延遲送出（測晚到付款） | C08 |
| `duplicateCount` | 同一事件 ID 重送 N 次 | C09 |
| `extraEventWithNewId` | 同一付款再送一個新事件 ID | C09 |
| `tamperAmount` | 事件金額故意改錯 | C09 |

- 退款：不串金流。REFUND_REQUIRED 的付款由管理者在管理頁按「標記已退款」，改為 REFUNDED。

## 8. 前端頁面與狀態

| 頁面 | 檔案 | 內容 |
|---|---|---|
| 登入 | `login.html` | 帳密登入 |
| 活動列表 | `events.html` | 已發布活動 |
| 活動詳情與搶票 | `event.html?id=` | 票種、參考剩餘量、開賣倒數、搶票按鈕 |
| 訂單 | `order.html?id=` | 狀態、保留期限倒數、付款按鈕、付款結果 |
| 模擬金流頁 | `sim-pay.html?paymentId=` | 金額與「付款成功／付款失敗」按鈕；管理者另見測試選項 |
| 我的訂單 | `my-orders.html` | 最新 20 筆 |
| 管理 | `admin.html` | 建立活動、批次建立帳號、對帳、需退款列表、節點狀態 |
| 展示控制台 | `demo.html` | 課堂展示用（管理者）。每 0.5 秒輪詢 `/api/admin/runtime`，依 `nodeId` 分節點保存再加總（經 ALB 每次可能由不同節點回應）；每 3 秒對選定活動執行對帳；每 5 秒讀 `/api/admin/cluster`。顯示三個保證（不超賣、流量擋在資料庫前、重送不重複扣票）、每秒搶票結果、各節點搶票延遲 P95、各流量閘門回答的請求數、Auto Scaling 目標台數與 ALB 可服務台數、各節點狀態（超過 10 秒無回應變灰）、付款與到期、事件時間線（含開賣、擴縮、健康檢查變化）與展示步驟。「重新計數」只在瀏覽器端設基準，不改伺服器資料；節點重啟後計數歸零時，保留重啟前的累計。**紀錄與重播**：每秒存一筆畫面狀態（最多 2 小時），可下載成 JSON（`version: 1`，含 frames 與 timeline）；載入後以 1／5／20 倍速重播，頂端標示「重播中（非即時資料）」。頁尾標明合成資料、模擬金流與真實系統執行的區別 |

**搶票按鈕的狀態**

| 狀態 | 畫面 |
|---|---|
| 尚未開賣 | 按鈕停用，依 `serverTime` 校正後倒數 |
| 可購買 | 「搶票」 |
| 送出中 | 停用，「處理中…」 |
| 429 | 「目前人數過多，自動重試中（n／3）」；3 次後「請稍後再試」 |
| 網路錯誤或 10 秒逾時 | 「正在確認…」，用原 key 重試 |
| HELD | 轉到訂單頁 |
| SOLD_OUT | 「已售完」；按鈕改為「再試一次」（產生新 key，之後若有票釋出仍可能買到） |
| NOT_ON_SALE（ENDED） | 「販售已結束」 |

**實作補充**：靜態頁面不必登入就能取得，資料一律經過需要登入的 API，未登入時由頁面轉到登入頁；定期更新剩餘量時，畫面內容沒變就不重建按鈕（避免吃掉使用者的點擊）；背景更新遇到伺服器暫時連不上時保留原畫面，不跳錯。

**Idempotency-Key 的產生與保存**：點「搶票」時以 `crypto.randomUUID()` 產生，存在 `sessionStorage` 的 `reserve:<ticketTypeId>`；重試時沿用；拿到明確結果（HELD、SOLD_OUT、NOT_ON_SALE、KEY_CONFLICT）後刪除。保留期限倒數只是顯示，是否逾期一律以伺服器為準。

## 9. 設定值

`application.yml`（括號內為 profile 覆寫）：

| 設定 | 預設 | 說明 |
|---|---|---|
| `demo.hold-duration` | `10m`（demo：`2m`；test：`5s`） | 保留期限；demo 用短一點，現場看得到到期釋放 |
| `demo.expiry.interval` | `5s` | 到期工作間隔 |
| `demo.expiry.batch-size` | `50` | 每批筆數 |
| `demo.db.lock-timeout` | `2s` | 預約與付款交易的 `lock_timeout`。逾時的 SQLState `55P03` 在 Spring 6 起預設不會被翻譯成可重試的例外，由 `DatabaseConfig` 的 `SQLExceptionTranslator` 對應為 `CannotAcquireLockException`，才會回 503 `DB_TIMEOUT` |
| `demo.db.statement-timeout` | `5s` | 同上，`statement_timeout`，作為 DB 端的保險 |
| `demo.reservation.tx-timeout` | `5s` | 搶票交易整體時限；必須明顯小於前端逾時 10 秒 |
| `spring.datasource.hikari.maximum-pool-size` | `10` | 每節點連線上限 |
| `spring.datasource.hikari.connection-timeout` | `2s` | 取連線逾時 |
| `demo.admission.permits` | `8` | 每節點同時進 DB 的搶票請求數 |
| `demo.admission.acquire-timeout` | `100ms` | 等許可的上限 |
| `demo.admission.retry-after-seconds` | `1` | 429 的 Retry-After |
| `demo.admission.per-user-in-flight` | `1` | 同一使用者在本節點的進行中上限 |
| `demo.cache.event-list-ttl` | `10s` | 活動列表快取 |
| `demo.cache.event-detail-ttl` | `1s` | 活動詳情與參考剩餘量快取 |
| `demo.cache.ticket-type-ttl` | `10s` | 搶票路徑用的票種資料（開賣時間、價格、活動狀態）快取；結束販售最多晚這麼久才在其他節點生效 |
| `demo.cache.sold-out-ttl` | `2s` | 售完快取 |
| `demo.security.bcrypt-strength` | `10`（test：`4`） | 密碼雜湊強度；測試降低以加快大量登入 |
| `server.tomcat.threads.max` | `200` | Tomcat 執行緒 |
| `server.shutdown` | `graceful` | 縮容時處理完進行中的請求 |
| `spring.lifecycle.timeout-per-shutdown-phase` | `20s` | 優雅關閉上限，小於 ALB 移除等待 30 秒 |
| `spring.session.timeout` | `30m` | session 期限 |
| `demo.webhook.secret` | 環境變數 `DEMO_WEBHOOK_SECRET`（本機預設 `local-dev-webhook-secret`） | HMAC 金鑰；AWS 上一律由 Parameter Store 帶入 |
| `demo.sim-provider.retry-delays` | `2s,5s,10s`（test：`100ms,200ms,400ms`） | 模擬金流 webhook 非 2xx 時的重送間隔 |
| `demo.expiry.enabled` | `true`（test：`false`，測試以程式呼叫） | 是否在本節點執行到期工作 |
| `demo.app-base-url` | 環境變數 | 模擬金流送 webhook 的目標。ALB 對外開放時設為 ALB 網址（webhook 可能落在其他節點）；ALB 仍限制來源 IP 時設為 `http://localhost:8080`，因為節點經公網打 ALB 會被安全群組擋下；留空時送到本節點自己的埠 |
| `demo.node-id` | 環境變數，預設主機名稱 | EC2 上為 instance ID |
| `demo.fault-injection.enabled` | `false` | 只在本機與測試環境開啟（第 12.2 節） |
| `spring.flyway.enabled` | `true` | 啟動時執行 migration；版本鎖定下，擴出的節點不會有待執行的 migration |

## 10. 可觀測性

- **標頭：**`X-Node-Id`、`X-Request-Id`（沿用 ALB 的 `X-Amzn-Trace-Id`，沒有就自行產生）、`X-App-Version`。k6 依 `X-Node-Id` 統計各節點承接的請求數，證明跨節點情境確實發生。
- **日誌：**JSON 格式輸出到 stdout，Docker 以 awslogs driver 送到 CloudWatch Logs（`/ticket-demo/app`，保留 7 天）。每行含 nodeId、requestId、userId、路徑、狀態碼、耗時、結果代碼。不記密碼、session、簽章。
- **自訂指標**（Micrometer CloudWatch，命名空間 `TicketDemo`，1 分鐘）：

| 指標 | 維度 |
|---|---|
| `reservation.result` 計數 | result（HELD、SOLD_OUT_DB、SOLD_OUT_CACHE、NOT_ON_SALE、REPLAY、BUSY、ERROR） |
| `reservation.tx.duration` 計時 | 無 |
| `admission.permits.in_use` 量值 | NodeId |
| `expiry.released` 計數 | 無 |
| `payment.webhook.outcome` 計數 | outcome |

- **儀表板：**以 CloudFormation 建一個 CloudWatch 儀表板：ALB 請求數與 `TargetResponseTime` p95、健康 target 數、ASG InService、RDS CPU 與連線數，以及上表指標。`ticket-loadgen` 另建 `ticket-demo-loadgen` 儀表板看壓測機 CPU、網路與 CPU credit。
- **應用層即時資料（展示控制台）：**CloudWatch 指標以 1 分鐘為單位，看不到逐秒變化，所以展示控制台另從應用取得秒級資料：各節點以 filter 量測搶票（`POST /api/reservations`）與活動讀取（`GET /api/events…`）的伺服器端耗時，存在記憶體的環狀陣列（最近 10 秒、最多 20,000 筆，`demo.latency.*`），由 runtime API 提供百分位數；Auto Scaling 與 ALB 健康狀態由 `/api/admin/cluster` 經 AWS API 讀取。兩種時間尺度分開呈現，不畫在同一條曲線上。

## 11. AWS 部署規格

### 11.1 Stack 劃分

| Stack | 內容 | 存在期間 |
|---|---|---|
| `ticket-base` | VPC 10.0.0.0/16、兩個公有子網路、兩個私有子網路、Internet Gateway、安全群組、ECR repository（保留最近 10 個映像）、結果用 S3 bucket（30 天後刪除）、CloudWatch Logs 群組 | 第一次上雲到結案 |
| `ticket-data` | RDS PostgreSQL 18、DB subnet group | 需要 DB 時建立，實驗告一段落即刪 |
| `ticket-app` | ALB、HTTPS／HTTP listener、target group、launch template、ASG、擴縮政策、IAM 角色、儀表板 | 每次實驗窗口建立，結束即刪 |
| `ticket-loadgen` | 一台 t3.small，安裝 k6 | 只在正式壓測時存在 |

所有資源標上 `Project=ticket-demo` 與 `Experiment=<參數>`。

### 11.2 主要資源設定

| 資源 | 設定 |
|---|---|
| 區域 | `ap-northeast-1`（東京） |
| 安全群組 | ALB：443（與 80 轉址）對外開放；完成 HTTPS 前改為只開放 `AllowedCidr` 參數（自己的 IP）。App：8080 只接受 ALB 安全群組。DB：5432 只接受 App 安全群組 |
| RDS | `db.t4g.micro`、PostgreSQL 18.x（部署前確認可用的小版本，若此型號不支援 18 版改用 `db.t4g.small`）、20 GiB gp3、Single-AZ、不公開、自動備份保留 1 天；明確設定 `DeletionPolicy: Delete`，因為 CloudFormation 對 RDS 的預設是刪除時留快照，留下的快照會持續計費 |
| 負載生成器 | `ticket-loadgen` 的 t3.small。正式壓測在 ALB 對外開放（HTTPS 完成）後進行；沒有網域時，`ticket-loadgen` 建立時自動把自己的公有 IP 加進 ALB 安全群組，刪除 stack 時一併移除 |
| 機密 | 部署腳本先以 CLI 建立 SecureString：`/ticket-demo/db-password`、`/ticket-demo/webhook-secret`、`/ticket-demo/admin-password`、`/ticket-demo/load-user-password`（壓測帳號共用密碼）；RDS 以 `{{resolve:ssm-secure:/ticket-demo/db-password}}` 取用 |
| DB 連線 | `jdbc:postgresql://<endpoint>:5432/ticket?sslmode=require`；RDS PostgreSQL 15 起預設 `rds.force_ssl=1`，不加密的連線會被拒絕 |
| 啟動範本 | t3.small、Amazon Linux 2023（SSM 公開參數取最新 AMI）、強制 IMDSv2、維持預設 Unlimited credit（記錄於實驗紀錄） |
| IAM 角色 | `AmazonSSMManagedInstanceCore`、ECR 唯讀、讀取 `/ticket-demo/*` 參數、寫 CloudWatch Logs、`cloudwatch:PutMetricData`，以及展示控制台用的唯讀權限 `autoscaling:DescribeAutoScalingInstances`、`DescribeAutoScalingGroups`、`DescribeScalingActivities`、`elasticloadbalancing:DescribeTargetHealth`（Describe 類 API 不支援指定資源，Resource 為 `*`） |
| ALB target group | HTTP 8080；健康檢查 `/health`，間隔 10 秒、逾時 5 秒、健康與不健康門檻各 2；deregistration delay 30 秒；不啟用 sticky session |
| ASG | 子網路為兩個公有子網路；Min／Desired／Max 參數預設 1／1／3；健康檢查類型 ELB；HealthCheckGracePeriod 120 秒；DefaultInstanceWarmup 120 秒（校準後調整） |
| 擴縮政策 | target tracking，`ALBRequestCountPerTarget`，`ResourceLabel` 以 ALB 與 target group 的 FullName 組成；目標值為參數（第 12.4 節換算） |
| HTTPS | 有網域時：ACM 憑證（DNS 驗證）＋443 listener，80 轉址到 443。沒有網域時：只開 80，限制 `AllowedCidr` |

**User data 流程**：安裝並啟動 Docker → 以 IMDSv2 取得 instance ID → 登入 ECR → 以 AWS CLI 讀取三個 SecureString → `docker run --restart=always -p 8080:8080`，帶入 `SPRING_PROFILES_ACTIVE=aws`、`DEMO_NODE_ID`、DB 連線資訊、`DEMO_WEBHOOK_SECRET`、`ADMIN_INITIAL_PASSWORD`、`DEMO_APP_BASE_URL`，並以 awslogs driver 輸出日誌。映像以 digest 指定（`ImageUri` 參數），確保同一實驗內版本一致。

課程版應用直接使用 RDS 主帳號；需要時可再建立應用專用的資料庫角色。

### 11.3 腳本（`infra/scripts/`）

| 腳本 | 作用 |
|---|---|
| `build-push.sh` | 以 `docker buildx --platform linux/amd64` 建置並推送到 ECR，輸出 digest |
| `init-secrets.sh` | 產生並寫入三個 SecureString（已存在就跳過） |
| `deploy.sh <stack>` | `aws cloudformation deploy` 指定的 stack |
| `update-app.sh <digest>` | 更新 `ImageUri` 後啟動 instance refresh 換版 |
| `prescale.sh <start> <end>` | 建立排程：開賣前把 Min 提高到 3、窗口後還原 |
| `teardown.sh` | 依 loadgen → app → data 的順序刪除；先刪排程動作 |
| `scan-leftovers.sh` | 以 `Project=ticket-demo` 標籤掃描各區域殘留資源，並另查 EC2、ELB、RDS、EBS、快照、彈性 IP；結果存檔 |
| `fetch-results.sh` | 從 S3 下載壓測結果 |
| `experiment-scale-in.sh <graceful\|abrupt>` | TC-08／C12：持續負載中移除一台節點，每 5 秒記錄 ASG 與 ALB 狀態變化（第 12.5 節） |
| `record-deployment.sh <標籤>`、`compare-deployments.sh <A> <B>` | TC-09：記錄各 stack 的範本雜湊、參數、資源、輸出鍵與漂移檢查，比對重建前後是否一致（第 12.5 節） |

**M0 最小打通**（企劃書 §11）：用當時的骨架映像依序部署 `ticket-base`、`ticket-data`、`ticket-app`（1 台），確認 `/health` 通過、登入可用（代表 DB 可連），截圖或存紀錄後執行 `teardown.sh` 與 `scan-leftovers.sh`。

### 11.4 實作說明（模組 6）

範本與腳本在 `ticket-demo/infra/`，操作步驟見該目錄的 README。實作時補充的決定：

- **網路**：不建 NAT Gateway。應用節點在公有子網路並有公有 IP（直接連 ECR、SSM、CloudWatch），安全群組只開 8080 給 ALB；RDS 在沒有對外路由的私有子網路。所有安全群組都在 `ticket-base`，各 stack 以 export／import 取用。
- **對外開放的保護**：`ticket-base` 以 CloudFormation Rule 禁止沒有網域時把 `AllowedCidr` 設成 `0.0.0.0/0`。
- **HTTPS**：`ticket-base` 有 `DomainName` 時建立 ACM 憑證（有 `HostedZoneId` 就自動 DNS 驗證）；`deploy.sh app` 讀出憑證 ARN 傳給 `ticket-app`，開 443 並把 80 轉址；有 hosted zone 時另建指向 ALB 的 alias 紀錄。
- **User data**：機密寫進只有 root 可讀的 env 檔再以 `--env-file` 帶入；容器記憶體上限為主機記憶體減 400 MiB（JVM heap 取 70%）；`--stop-timeout 30`；awslogs 用 non-blocking 模式；`APP_VERSION` 設為映像 digest 前 12 碼，`X-App-Version` 可直接對應映像。
- **IMDS**：強制 IMDSv2；應用節點 hop limit 設 2，讓模組 7 的容器內 CloudWatch 指標取得角色憑證。
- **ASG**：設定 `IgnoreUnmodifiedGroupSizeProperties`，`prescale.sh` 改過的 Min／Desired 不會被下一次 stack 更新改回；`update-app.sh` 的 instance refresh 用 MinHealthy 100%／MaxHealthy 200%（先開新節點）。
- **RDS**：`deploy.sh data` 先查該型號可用的最新 PostgreSQL 18 小版本再帶入；關閉自動小版本升級；`DeleteAutomatedBackups: true`。
- **`aws` profile**（`application-aws.yml`）：`server.forward-headers-strategy: native`（ALB 轉來 HTTPS 時 cookie 帶 `Secure`）、ECS 格式 JSON 日誌（`service.node.name` 為 instance ID，請求範圍內另有 `requestId`、`nodeId`）。
- **負載生成器**：k6 同樣用 Docker 的 `grafana/k6:2.3.0`；`deploy.sh loadgen` 先把 `load-test/` 同步到 S3，機器開機時下載；`ticket-upload-results` 上傳結果，本機以 `fetch-results.sh` 下載。
- **本機驗證**：cfn-lint 與 shellcheck（含範本中的 user data）無問題；映像以 aws profile 連「只接受 SSL」的 PostgreSQL 18 實際跑過；腳本以假的 `aws` 指令乾跑過完整流程。驗證時發現鎖逾時回 500 的問題，已修正並加入測試（第 9 節 `demo.db.lock-timeout`）。

## 12. 測試規格

### 12.1 整合測試（Testcontainers，本機與 CI）

依企劃書 C01～C13，配合本規格調整如下：

| 編號 | 測試內容 | 通過條件 |
|---|---|---|
| C01 | 容量 1，50 個不同使用者同時搶（客戶端遇 429 依規則重試，直到拿到明確結果） | 恰好 1 筆 HELD、49 筆 SOLD_OUT；對帳差異 0 |
| C02 | 容量 100，300 個不同購買意圖 | 恰好 100 筆 HELD；對帳差異 0 |
| C03 | 同一把 key 依序 20 次＋同時 20 次 | 只有 1 筆訂單、只扣 1 張 |
| C04 | 同一把 key 換票種 | 422 KEY_CONFLICT；訂單與庫存不變 |
| C05 | 故障注入：扣量後、建單後（提交前） | 整筆回滾，庫存不變；原 key 重試成功一次 |
| C06 | 故障注入：提交後、回應前 | 客戶端收到錯誤；原 key 重試回播同一訂單，只扣 1 張 |
| C07 | 兩個以上到期工作同時執行 | 每筆訂單只過期一次、庫存只回補一次 |
| C08 | 付款與到期競爭，含 decision_time 等於期限的邊界 | 逾期的成功付款成為 REFUND_REQUIRED；不會確認逾期訂單 |
| C09 | 同一事件重送、同一付款換新事件 ID、金額不符；故障注入：寫入事件後、更新訂單前 | 重送後只處理一次；沒有重複確認；金額不符的付款為 FAILED |
| C10 | 訂單過期後以原 key 重試；SOLD_OUT 後以原 key 重試 | 前者回播原訂單並附 EXPIRED 狀態；後者重新判斷（有票被釋放時可成功），且不重複扣票 |
| C11 | 讀寫他人訂單與付款；一般帳號呼叫管理 API；一般帳號使用模擬金流的測試選項；webhook 簽章錯誤 | 分別為 404、403、403、401；資料不變 |
| C12 | 壓測中停掉一台節點的容器、終止執行個體、受控縮容 | 已提交的訂單都查得到；對帳差異 0；到期工作由其他節點繼續 |
| C13 | 已發布活動無法修改容量；每次測試後對帳 | 沒有修改 API；每次對帳差異 0 |

C12 在雲端執行；C11 的外部存取部分也在雲端再驗一次。併發測試以 `ExecutorService` 加 `CountDownLatch` 讓請求同時起跑，每個執行緒用自己的 HTTP 連線。

### 12.2 故障注入

`FaultInjector` bean，只在 `demo.fault-injection.enabled=true` 時生效；測試透過程式設定「下一次經過某注入點時拋出例外」。注入點：

`RESERVATION_AFTER_INVENTORY_UPDATE`、`RESERVATION_AFTER_ORDER_INSERT`、`RESERVATION_AFTER_COMMIT`、`WEBHOOK_AFTER_EVENT_INSERT`、`EXPIRY_AFTER_ORDER_UPDATE`。

公網展示環境一律關閉，不提供任何開啟的 API。

### 12.3 k6 腳本（`load-test/`）

| 腳本 | 用途 | 執行方式 |
|---|---|---|
| `lib/common.js` | 登入（每個 VU 用自己的帳號與 cookie jar，第一次 iteration 登入，標記 `type=login`，不計入結果）、CSRF、key 產生、結果分類、依 `X-Node-Id` 計數、對帳、精簡摘要 | — |
| `setup-data.js` | 以管理者批次建立帳號（預設 2,000 個；重複執行安全）。測試活動由各情境腳本在 `setup()` 自己建立，`teardown()` 自動對帳 | 第一次 run 前 |
| `sustained.js` | 持續負載：80% 讀取（活動詳情 60%、活動列表 10%、我的訂單 10%）、20% 搶票（每次新 key）；票種模式 `HOT`（單一票種）或 `SPREAD`（10 個票種）；容量設為足夠大，避免中途售完 | `constant-arrival-rate`，`RATE`、`DURATION` 由環境變數指定 |
| `scarcity.js` | 稀缺競爭：所有 VU 等到同一個起跑時間（`START_AT`）才送出 | `per-vu-iterations`，例如 300 VU × 1 |
| `spike.js` | 開賣尖峰：10 秒內升到尖峰、維持 2 分鐘、30 秒內降下；容量設在尖峰中途會賣完 | `ramping-arrival-rate` |
| `demo-last-ticket.js` | 現場展示：容量 1，50 人同時搶，列出得標者與各節點分布 | 一鍵執行 |
| `demo-retry.js` | 現場展示：同一把 key 送 20 次，只產生 1 筆訂單 | 一鍵執行 |

**門檻**（寫在 k6 `thresholds`）：`http_req_duration{type:read}` p(95) < 1000；`reserve_held_duration` p(95) < 2000；`technical_failures` rate < 1%；`admission_rejects` 另外報告。請求在送出時只能帶 `type` 標籤（結果要等回應才知道），所以「成功保留的延遲」與各種搶票結果改用自訂指標：`reserve_held_duration`（Trend）、`reserve_result_*`（Counter）、`node_hits`（Counter，tag `node`）。

**執行方式**：`load-test/run-k6.sh` 用 Docker 的 `grafana/k6:2.3.0` 執行，不必安裝 k6；本機預設打 `http://host.docker.internal:8080`，AWS 上設 `BASE_URL`。

**結果輸出**：以 `handleSummary()` 寫出精簡摘要與完整 JSON，並以 `--out json` 保存原始結果；`tools/node-distribution.mjs` 從原始結果統計各節點承接的請求數。AWS 上跑完由腳本上傳到 S3。每次 run 記錄：映像 digest、ASG 設定、目標值、負載參數、起訖時間。

### 12.4 實驗流程

1. **校準**：固定 1 台，用 `sustained.js`（`HOT`）逐級增加 `RATE`，找出仍符合延遲與錯誤率目標的最大可持續請求率 `R1`。
2. **換算擴縮目標值**：`TargetValue = R1 × 0.7 × 60`（每 target、每分鐘請求數；0.7 為餘裕）。
3. **正式比較**：依企劃書 §10.3 的精簡矩陣執行（固定 1 台、固定 2 台、動態 1～3 台、預先擴容、正常負載驗收）。若可負擔的負載始終低於 `R1`，依企劃書 §9.1 改用展示用門檻，並在報告中標明。
4. **開賣尖峰**：`spike.js` 跑兩次，一次只靠動態擴縮，一次先執行 `prescale.sh`；比較開賣第一分鐘的 429 比例、延遲與各節點承接量。
5. **每次 run 之後**：呼叫對帳 API，差異必須為 0；結果上傳 S3。
6. **壓測機不可成為瓶頸**：`run-k6.sh` 在壓測機上每 5 秒記錄 CPU（`results/host-*.txt`），跑完列出最高值；超過 70% 的 run 要在報告中標註，必要時改用 t3.medium 或兩台壓測機重跑。同時看 `ticket-demo-loadgen` 儀表板。

### 12.5 補充實驗：節點移除與重建（討論彙整 TC-08、TC-09）

**TC-08 優雅縮容與節點故障**：問題是「移除節點時，正在處理的搶票請求會不會失敗、資料是否仍正確」。

| 步驟 | 內容 |
|---|---|
| 準備 | 固定 2 台（`MinSize=1 DesiredCapacity=2 MaxSize=2`）；壓測機跑 `sustained.js`（`RATE` 為 R1 的一半、`DURATION=5m`）；展示控制台點選「開賣中優雅縮容」或「開賣中節點故障」 |
| 優雅縮容 | 負載進行約 1 分鐘時執行 `experiment-scale-in.sh graceful`：經 Auto Scaling 終止，ALB 先 draining 30 秒、容器 `--stop-timeout 30` 內 Spring 優雅關閉 20 秒 |
| 節點故障（對照組） | 同樣條件執行 `experiment-scale-in.sh abrupt`：直接終止 EC2，進行中的請求中斷 |
| 觀察 | k6 的 `technical_failures` 與各狀態碼、腳本的逐步紀錄（draining 開始與結束、ALB 健康台數回到 desired 的時間）、控制台的事件時間線與延遲 |
| 通過條件 | 優雅縮容：`technical_failures` 為 0（429 不算失敗）；故障組：失敗只出現在終止當下的短暫區間，客戶端用原 key 重試後沒有重複扣票；兩組事後對帳差異都為 0 |

本機可先用 `compose.cluster.yaml`（兩個節點＋nginx 代替 ALB）演練：`docker compose -f compose.cluster.yaml stop app-b`（SIGTERM，優雅關閉）與 `kill app-b`（直接中斷）。nginx 沒有 ALB 的 deregistration delay，數字只用來確認流程，不能代替 AWS 上的結果。2026-10-22 本機演練（`sustained.js` 30／秒、50 秒，中途移除 app-b）兩種方式的技術失敗都是 0：nginx 對連不上的節點會立刻改送另一台，ALB 則要等健康檢查連續失敗 2 次（約 20 秒）才停止分流，所以兩者的差異只能在 AWS 上量到。

**TC-09 IaC 重建一致性**：問題是「刪掉整套環境後，能否用同一份範本重建出等價的環境」。

1. 部署完成後執行 `record-deployment.sh before`（含 CloudFormation 漂移檢查與 `X-App-Version`）。
2. `teardown.sh`（保留 base），再以相同參數與同一個映像 digest 依序 `deploy.sh data`、`deploy.sh app`。
3. 執行 `record-deployment.sh after`，再 `compare-deployments.sh before after`：範本雜湊、參數、資源邏輯 ID 與型別、輸出鍵、漂移狀態都應相同；實體 ID 與時間另存，不列入比較。
4. 重建後跑 `demo-retry.js` 與對帳，確認功能等價；記錄重建所花的時間與費用。

## 13. 專案結構與開發順序

```text
ticket-demo/
├── pom.xml
├── Dockerfile
├── src/main/java/demo/ticket/
│   ├── TicketApplication.java
│   ├── config/        Security、Session、Cache、Admission、NodeInfo、Metrics
│   ├── common/        ApiError、ErrorCode、RequestIdFilter、FaultInjector
│   ├── user/          登入、AdminBootstrap、批次建立帳號
│   ├── event/         活動與票種查詢、管理者建立活動、快取
│   ├── reservation/   ReservationController、ReservationService、AdmissionGate、SoldOutCache
│   ├── order/         訂單查詢
│   ├── payment/       建立付款、webhook、SimProviderController、WebhookDispatcher
│   ├── expiry/        ExpiryJob
│   ├── admin/         對帳、需退款、runtime
│   └── cluster/       展示控制台的 Auto Scaling 與 ALB 狀態（AWS SDK，只在 aws profile 啟用）
├── src/main/resources/
│   ├── application.yml、application-demo.yml、application-aws.yml
│   ├── db/migration/  V1__schema.sql、V2__spring_session.sql
│   └── static/        各頁面 HTML、js/、css/（含展示控制台 demo.html）
├── src/test/java/...  C01～C13
├── compose.yaml、compose.cluster.yaml   本機資料庫；本機多節點演練環境
├── load-test/         k6 腳本
└── infra/
    ├── cloudformation/ base.yaml、data.yaml、app.yaml、loadgen.yaml
    ├── scripts/        第 11.3 節的腳本
    ├── local-cluster/  本機演練用的 nginx 設定
    └── diagrams/       網路架構圖（SVG、PNG）
```

**交給 AI 的開發順序**：每次只給一個模組，附上本規格的對應章節與驗收案例；收到程式後依企劃書 §6.3 審查。

| 順序 | 模組 | 給 AI 的章節 | 完成條件 |
|---|---|---|---|
| 1 | 骨架、DDL、登入、管理者啟動 | 2、4、6（登入）、9、10 | 本機可登入；Flyway 建表成功 |
| 2 | 活動、快取、搶票、流量閘門 | 3、5.1、6.2 | C01～C06、C10、C13 通過 |
| 3 | 付款、模擬金流、到期、對帳 | 5.2～5.5、7 | C07～C09、C11 通過 |
| 4 | 前端頁面 | 8 | 能在瀏覽器走完購票與付款 |
| 5 | k6 腳本 | 12.3 | 本機能跑 `sustained.js` 與 `scarcity.js` |
| 6 | CloudFormation 與腳本 | 11 | M0 打通並完整刪除 |
| 7 | 儀表板與實驗腳本 | 10、12.4 | 能產出一次完整的實驗紀錄 |

## 14. 與企劃書的差異

實作細節以本規格為準，企劃書的目標、驗收門檻與時程不變。

| 項目 | 企劃書（R3 草稿） | 本規格 | 理由 |
|---|---|---|---|
| 請求紀錄 | 另有 `booking_requests` 表，售完與未開賣也保存 | 訂單即請求紀錄，只保存成功保留 | 售完風暴時不必每個請求都寫 DB；未保存的拒絕沒有造成變更，重試安全 |
| 未開賣與售完 | 進交易後判定 | 進 DB 前就拒絕（開賣時間快取、售完快取） | 流量處理的核心 |
| 流量控制 | 只有「有限佇列」原則 | 預約許可、每人進行中限制、429＋Retry-After、前端重試規則 | 讓過載變成快速拒絕 |
| 補償待辦 | `compensation_jobs` 表 | 付款狀態 REFUND_REQUIRED → 管理者標記 REFUNDED | 一般金流的做法，少一張表 |
| 同訂單額外款項 | 獨立處理 | 一張訂單同時最多一筆待付款、最多一筆成功付款（唯一索引），流程上不會發生 | 以約束消除情境 |
| 內部測試端點 | `/internal/simulated-payment-events` | 改為模擬金流的管理者測試選項；故障注入只能用設定開啟 | 對外沒有可觸發的內部端點 |
| 重跑測試 | 受控重置庫存 | 每次 run 建新活動；不提供重置 | 更簡單，也不會破壞庫存守恆 |
| migration | 由受控部署步驟執行 | 應用啟動時執行 Flyway；同一實驗鎖定映像版本 | 少一個部署步驟；Flyway 有鎖可防並行執行 |
| C10 | 回播已保存的未開賣／售完結果 | 這兩種結果不保存，重試時重新判斷 | 配合請求紀錄的改變 |
| C13 | 線上重設配額遭拒；受控重置 | 不提供修改容量的 API | 同上 |

## 15. 需要你決定的事

| 事項 | 影響 | 在你決定前的處理 |
|---|---|---|
| 課程條件：截止日、組員與時數、老師指定的技術、是否允許用 AI | 若指定其他語言或框架，第 2 節要換；若不允許 AI，時程要重排 | 先照本規格；**第 1 週問到答案前，不要大量寫程式** |
| 預算與帳號：上限與口徑、AWS 帳號狀態、有沒有網域、展示時數 | 決定能不能上雲、能開多久；沒有網域就只能限 IP 的 HTTP | 本機開發照常；確認前不建立任何收費資源，M0 順延 |
