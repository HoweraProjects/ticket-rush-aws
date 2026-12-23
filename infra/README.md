# infra：AWS 部署

依規格書第 11 節。**目前只在本機驗證過語法、映像與腳本流程，尚未實際部署到 AWS**；部署前請先確認預算與帳號（規格書第 15 節）。

## 需要的工具

- AWS CLI v2，已設定好憑證（`aws sts get-caller-identity` 可用）
- Docker（含 buildx）、curl
- Windows 請用 Git Bash 執行 `scripts/` 裡的腳本；macOS 與 Linux 直接用內建的 Terminal（腳本相容 macOS 內建的 bash 3.2 與 BSD 工具）
- 區域預設 `ap-northeast-1`，可用 `AWS_REGION` 改

## 檔案

| 檔案 | 內容 |
|---|---|
| `cloudformation/base.yaml` | `ticket-base`：VPC、2 公有＋2 私有子網路、安全群組（ALB／App／DB／loadgen）、ECR（保留 10 個映像）、結果用 S3（30 天）、日誌群組 `/ticket-demo/app`（7 天）；有網域時建立 ACM 憑證 |
| `cloudformation/data.yaml` | `ticket-data`：RDS PostgreSQL 18、DB subnet group；刪除時不留快照 |
| `cloudformation/app.yaml` | `ticket-app`：ALB、listener、target group、launch template（user data 啟動容器）、ASG、target tracking、IAM 角色（含展示控制台讀 Auto Scaling／ALB 狀態的唯讀權限）、儀表板 |
| `cloudformation/loadgen.yaml` | `ticket-loadgen`：一台 t3.small，Docker 版 k6，腳本從 S3 同步；另建 `ticket-demo-loadgen` 儀表板看壓測機 CPU |
| `scripts/lib.sh` | 共用設定（區域、stack 名稱、Windows 相容處理） |
| `scripts/init-secrets.sh` | 建立 4 個 SecureString（已存在就跳過，不顯示值） |
| `scripts/build-push.sh` | 打包 jar、建置 linux/amd64 映像、推送到 ECR、輸出 digest；`--local` 只在本機建置 |
| `scripts/deploy.sh <stack>` | 建立或更新 `base`／`data`／`app`／`loadgen`，可加 `Key=Value` 覆寫參數 |
| `scripts/update-app.sh [digest]` | 更新 `ImageUri` 後以 instance refresh 換版（先開新節點、健康後才關舊的） |
| `scripts/prescale.sh <開始> <結束>` | 排程：開賣前 Min／Desired 提高到 3，窗口後還原 Min；`--clear` 刪除排程 |
| `scripts/teardown.sh` | 刪排程動作 → 依 loadgen → app → data 刪除；`--all` 連 base 一起刪；`--yes` 不再確認 |
| `scripts/scan-leftovers.sh` | 各區域依標籤掃描，另查部署區域內所有計費資源；結果存到 `scan-results/` |
| `scripts/fetch-results.sh` | 下載 S3 上的壓測結果到 `load-test/results/aws/` |
| `scripts/experiment-scale-in.sh <graceful\|abrupt>` | TC-08：持續負載中經 Auto Scaling 優雅移除一台，或直接終止一台；每 5 秒記錄 ASG 與 ALB 狀態到 `experiment-records/` |
| `scripts/record-deployment.sh <標籤>` | TC-09：記錄各 stack 的範本雜湊、參數、資源、輸出鍵與漂移檢查到 `deployment-records/<標籤>/` |
| `scripts/compare-deployments.sh <A> <B>` | TC-09：比對兩次紀錄，確認重建後的環境等價 |
| `local-cluster/nginx.conf` | 本機多節點演練（`compose.cluster.yaml`）用的負載平衡設定 |
| `diagrams/` | 網路架構圖三張（SVG 與 PNG），見下一節 |

## 架構圖

| 圖 | 內容 |
|---|---|
| [01-network-overview](diagrams/01-network-overview.png) | VPC、四個子網路、Internet Gateway、ALB、應用節點、負載生成器、RDS，以及 VPC 外的 ECR、SSM、CloudWatch、S3、ACM |
| [02-security-groups](diagrams/02-security-groups.png) | 進入方向的安全群組鏈：ALB 80／443 → App 8080 → DB 5432 |
| [03-outbound](diagrams/03-outbound.png) | 應用節點不經 NAT、經 Internet Gateway 連 ECR、SSM、CloudWatch |

每張都有 SVG（可縮放、可再編輯）與 PNG（2 倍解析度，可直接貼進報告或簡報）。依目前的四個範本繪製；改了範本要同步更新。

![網路架構總覽](diagrams/01-network-overview.png)

## M0 最小打通

```bash
cd infra/scripts
./init-secrets.sh
./deploy.sh base          # AllowedCidr 預設為目前的公有 IP/32
./build-push.sh           # 映像 digest 記在 infra/.state/image-uri
./deploy.sh data          # 先查這個型號可用的最新 PostgreSQL 18；約 5～10 分鐘
./deploy.sh app           # 等到 target 健康，印出網址與儀表板連結
```

開瀏覽器到印出的網址，以 `admin` 登入；密碼用下面的指令讀：

```bash
aws ssm get-parameter --name /ticket-demo/admin-password --with-decryption --query Parameter.Value --output text
```

確認 `/health` 與登入可用、截圖後清除：

```bash
./teardown.sh
./scan-leftovers.sh
```

`ticket-base` 留到結案（ECR、S3、日誌與網路幾乎不計費；會計費的是 app 與 data）。結案時 `./teardown.sh --all`。

## 正式壓測

```bash
./deploy.sh loadgen       # 先把 load-test/ 上傳到 S3；自動把這台的公有 IP 加進 ALB 安全群組
aws ssm start-session --target <InstanceId>    # deploy.sh 會印出完整指令
```

連進去之後：

```bash
sudo -i
cd /opt/load-test
./run-k6.sh setup-data.js
./run-k6.sh sustained.js -e RATE=50 -e DURATION=5m
ticket-upload-results     # 上傳 results/ 到 S3
```

`BASE_URL`、`ADMIN_PASSWORD`、`USER_PASSWORD`（`/ticket-demo/load-user-password`）在登入時自動帶入。回到本機用 `./fetch-results.sh` 下載。改了 k6 腳本要重新 `./deploy.sh loadgen`（會重新上傳），再在機器上執行 `ticket-sync-scripts`。

壓測機上 `run-k6.sh` 每 5 秒記錄壓測機自己的 CPU（`results/host-*.txt`），超過 70% 會提示；也可看 CloudWatch 的 `ticket-demo-loadgen` 儀表板。

## 補充實驗（TC-08、TC-09）

詳細步驟與通過條件見規格書第 12.5 節。

```bash
./experiment-scale-in.sh graceful      # 壓測進行中執行；對照組改用 abrupt
./record-deployment.sh before
./teardown.sh && ./deploy.sh data && ./deploy.sh app
./record-deployment.sh after
./compare-deployments.sh before after
```

## 常用參數

| Stack | 參數 | 預設 | 說明 |
|---|---|---|---|
| base | `AllowedCidr` | 目前的公有 IP/32 | 可連 ALB 的來源；有網域（HTTPS）才允許 `0.0.0.0/0` |
| base | `DomainName`、`HostedZoneId` | 空 | 有網域時建立 ACM 憑證；有 hosted zone 就自動驗證 |
| data | `DbInstanceClass` | `db.t4g.micro` | 不支援 18 版時改 `db.t4g.small` |
| app | `MinSize`／`DesiredCapacity`／`MaxSize` | 1／1／3 | 固定台數實驗把三個設成一樣 |
| app | `TargetRequestsPerTarget` | 2100 | 校準後改為 R1 × 0.7 × 60 |
| app | `SpringProfiles` | `aws` | `aws,demo` 把保留期限縮為 2 分鐘 |
| app | `AppBaseUrl` | `http://localhost:8080` | webhook 目標；ALB 對外開放後可改為 ALB 網址 |
| 全部 | 環境變數 `EXPERIMENT` | `dev` | 寫進 `Experiment` 標籤 |

例：固定 2 台

```bash
./deploy.sh app MinSize=2 DesiredCapacity=2 MaxSize=2
```

## 設計重點

- **不建 NAT Gateway**：應用節點放在公有子網路並有公有 IP，但安全群組只開 8080 給 ALB；RDS 在沒有對外路由的私有子網路。
- **機密**：`/ticket-demo/db-password`、`webhook-secret`、`admin-password`、`load-user-password` 四個 SecureString。節點開機時讀出，寫進只有 root 可讀的 env 檔，不出現在映像、範本或 `docker run` 的命令列。
- **DB 連線用 `sslmode=require`**：RDS PostgreSQL 15 起預設 `rds.force_ssl=1`，不加密的連線會被拒絕。
- **容器**：記憶體上限為主機記憶體減 400 MiB，JVM heap 取其 70%（t3.small 約 1 GiB）；`--stop-timeout 30` 配合 Spring 優雅關閉 20 秒與 ALB 移除等待 30 秒；日誌以 awslogs 的 non-blocking 模式送出，CloudWatch 變慢也不會拖慢請求。
- **IMDSv2 必填**；應用節點 hop limit 設 2，模組 7 的容器內 CloudWatch 指標才拿得到角色憑證。
- **擴縮**：target tracking 的 `ResourceLabel` 由 ALB 與 target group 的 FullName 組成；ASG 設定 `IgnoreUnmodifiedGroupSizeProperties`，`prescale.sh` 的排程改過的 Min／Desired 不會在下次更新 stack 時被改回去。
- **換版**：映像一律以 digest 指定；`update-app.sh` 的 instance refresh 用 MinHealthy 100%／MaxHealthy 200%，先開新節點再關舊的。
- **RDS**：`DeletionPolicy: Delete`、不留最終快照、刪除自動備份；關閉自動小版本升級，同一個 stack 內版本固定。
- **儀表板 `ticket-demo`**：ALB 請求數與 4xx／5xx、TargetResponseTime p50／p95、每台請求數（含目標值線）、健康 target 與 ASG 節點數、EC2 與 RDS CPU、RDS 連線數。應用自訂指標在模組 7 加入。

## 本機驗證結果（2026-10-21）

| 項目 | 結果 |
|---|---|
| cfn-lint 1.58.0（含 informational 規則） | 4 個範本 0 個問題 |
| shellcheck 0.11.0 | `scripts/*.sh`、`load-test/run-k6.sh`、從範本取出的兩段 user data：0 個問題 |
| 映像 | `build-push.sh --local` 建置 linux/amd64、以非 root 使用者 `app` 執行，約 514 MB |
| 容器（aws profile）連「只接受 SSL」的 PostgreSQL 18 | 7 秒內健康；10 條 DB 連線皆為 TLS 1.3；`X-Node-Id`、`X-App-Version` 正確；帶 `X-Forwarded-Proto: https` 時 session cookie 有 `Secure`；日誌為 JSON（ECS），每行含節點、請求範圍內含 `requestId`；`docker stop` 1 秒內優雅關閉 |
| 鎖逾時 | 另一個交易鎖住庫存列時，搶票回 503 `DB_TIMEOUT`＋`Retry-After: 1`，原 key 重試成功（此項在驗證中發現原本回 500，已修正並加測試） |
| 腳本乾跑 | 以假的 `aws`、`curl` 走過四個 stack 的部署、換版、預先擴容、清除、殘留掃描、下載結果，確認流程與送出的參數 |

尚未驗證（需要 AWS 帳號）：實際建立 stack、`db.t4g.micro` 在東京區的 PostgreSQL 18 可用性、user data 在 Amazon Linux 2023 上的執行、ACM 與 Route 53、instance refresh、Session Manager 連線。
