#!/usr/bin/env bash
# 用 Docker 的 grafana/k6 執行壓測腳本，結果寫到 load-test/results/。
# 用法：./run-k6.sh <腳本> [k6 的 -e 參數…]
# 每次執行在 results/ 留下：raw-*.json（k6 原始資料）、k6-*.log（k6 終端輸出）、
#   本機多節點環境（compose.cluster.yaml）在跑時另存 app-*.log（這段期間各節點的應用日誌，含每請求一行的存取日誌）
# 例：  ADMIN_PASSWORD=... USER_PASSWORD=... ./run-k6.sh sustained.js -e RATE=20 -e DURATION=1m
#
# 環境變數：
#   BASE_URL        應用網址；預設 http://host.docker.internal:8080（容器內連到本機）
#   ADMIN_PASSWORD  管理者密碼（必填）
#   USER_PASSWORD   壓測帳號共用密碼（setup-data.js 與各情境需要）
#   USER_PREFIX     壓測帳號前綴，預設 load
#   K6_IMAGE        預設 grafana/k6:2.3.0
set -euo pipefail

script="${1:?用法：./run-k6.sh <腳本> [-e KEY=VALUE …]}"
shift
here="$(cd "$(dirname "$0")" && pwd)"
image="${K6_IMAGE:-grafana/k6:2.3.0}"
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
name="$(basename "$script" .js)"
mkdir -p "$here/results"

# Git Bash（Windows）會改寫以 / 開頭的參數，關掉這個行為
export MSYS_NO_PATHCONV=1

# 壓測機本身的 CPU（Linux 上才有 vmstat，例如 ticket-loadgen）：每 5 秒記一筆，確認壓測機不是瓶頸
host_log=""
if command -v vmstat >/dev/null 2>&1; then
  host_log="$here/results/host-$name-$stamp.txt"
  vmstat -n 5 > "$host_log" &
  vmstat_pid=$!
  trap 'kill "$vmstat_pid" 2>/dev/null || true' EXIT
fi

# 應用日誌從這一刻起擷取；docker compose logs --since 吃 RFC 3339 時間
since="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
k6_log="$here/results/k6-$name-$stamp.log"
k6_status=0

docker run --rm -i \
  -v "$here:/scripts" -w /scripts \
  -e BASE_URL="${BASE_URL:-http://host.docker.internal:8080}" \
  -e ADMIN_PASSWORD="${ADMIN_PASSWORD:-}" \
  -e USER_PASSWORD="${USER_PASSWORD:-}" \
  -e USER_PREFIX="${USER_PREFIX:-load}" \
  "$image" run --out "json=results/raw-$name-$stamp.json" "$@" "$script" 2>&1 | tee "$k6_log" || k6_status=$?

echo "原始結果：$here/results/raw-$name-$stamp.json"
echo "k6 輸出：$k6_log"

# 打的是本機、且本機多節點環境在跑：把這段期間的應用日誌存下來（容器 down 之後就看不到了）
cluster_file="$here/../compose.cluster.yaml"
case "${BASE_URL:-http://host.docker.internal:8080}" in
  *host.docker.internal*|*localhost*|*127.0.0.1*)
    if [[ -n "$(docker compose -f "$cluster_file" ps -q app-a app-b 2>/dev/null)" ]]; then
      app_log="$here/results/app-$name-$stamp.log"
      docker compose -f "$cluster_file" logs --no-color --since "$since" app-a app-b > "$app_log" 2>&1 || true
      echo "應用日誌：${app_log}（$(wc -l < "$app_log" | tr -d ' ') 行）"
      # 伺服器端看到的搶票結果（存取日誌），可與上面 k6 從客戶端統計的結果對照
      server_counts="$(awk '/demo\.ticket\.access/ && /POST \/api\/reservations / {
          node = $1; sub(/-[0-9]+$/, "", node)
          for (i = 1; i <= NF; i++) if ($i == "/api/reservations") { count[node "\t" $(i + 1) " " $(i + 2)]++; break }
        }
        END { for (k in count) print "  " k "\t" count[k] }' "$app_log" | sort)"
      if [[ -n "$server_counts" ]]; then
        echo "伺服器端搶票結果（存取日誌；節點、狀態碼與結果代碼、次數）："
        echo "$server_counts"
      fi
    fi
    ;;
esac
if [[ -n "$host_log" ]]; then
  kill "$vmstat_pid" 2>/dev/null || true
  # 第 15 欄是 idle；前兩行是標題，第三行是開機以來的平均，不算
  peak="$(awk 'NR > 3 { busy = 100 - $15; if (busy > max) max = busy } END { print max + 0 }' "$host_log")"
  echo "壓測機 CPU 最高 ${peak}%（每 5 秒取樣：${host_log}）"
  if (( peak > 70 )); then
    echo "注意：壓測機 CPU 超過 70%，這次結果可能受壓測機本身限制，報告中要標註"
  fi
fi
if command -v node >/dev/null 2>&1; then
  # 用相對路徑，避免 Windows 上的路徑轉換問題
  (cd "$here" && node tools/node-distribution.mjs "results/raw-$name-$stamp.json")
fi

exit "$k6_status"
