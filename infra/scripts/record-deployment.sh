#!/usr/bin/env bash
# IaC 重建實驗（規格書第 12.5 節 TC-09）：把目前各 stack 的設定存成可比對的紀錄。
# 用法：./record-deployment.sh <標籤>        例如 ./record-deployment.sh before-rebuild
# 每個 stack 存兩個檔：
#   <stack>.spec.txt      重建後應該相同的部分：範本雜湊、參數、資源（邏輯 ID 與型別）、輸出的鍵、漂移檢查結果
#   <stack>.instance.txt  每次部署都會不同的部分：實體 ID、輸出的值、時間
# 之後用 ./compare-deployments.sh <標籤A> <標籤B> 比對兩次的 spec。紀錄存到 infra/deployment-records/<標籤>/。
source "$(dirname "$0")/lib.sh"
need aws

label="${1:-}"
[[ "$label" =~ ^[A-Za-z0-9._-]+$ ]] || die "用法：record-deployment.sh <標籤>（英數字、.、_、-）"
dir="$INFRA_DIR/deployment-records/$label"
[[ -e "$dir" ]] && die "$dir 已存在，請換一個標籤"
mkdir -p "$dir"

sha() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# 漂移檢查：確認實際資源沒有被手動改過（免費）
drift_status() {
  local id status
  id="$(awsq cloudformation detect-stack-drift --stack-name "$1" --query StackDriftDetectionId --output text)"
  for _ in $(seq 1 60); do
    status="$(awsq cloudformation describe-stack-drift-detection-status --stack-drift-detection-id "$id" \
      --query '[DetectionStatus, StackDriftStatus]' --output text | tr '\t' ' ')"
    [[ "$status" == DETECTION_IN_PROGRESS* ]] || break
    sleep 5
  done
  printf '%s' "$status"
}

recorded=0
for target in base data app loadgen; do
  stack="ticket-$target"
  stack_exists "$stack" || continue
  recorded=$((recorded + 1))
  echo "記錄 $stack …"
  {
    echo "# $stack"
    echo "template-sha256: $(sha "$TEMPLATES_DIR/$target.yaml")"
    echo "status: $(stack_status "$stack")"
    echo "drift: $(drift_status "$stack")"
    echo "## parameters"
    awsq cloudformation describe-stacks --stack-name "$stack" \
      --query 'Stacks[0].Parameters[].[ParameterKey, ParameterValue]' --output text | sort
    echo "## resources"
    awsq cloudformation list-stack-resources --stack-name "$stack" \
      --query 'StackResourceSummaries[].[LogicalResourceId, ResourceType]' --output text | sort
    echo "## output keys"
    awsq cloudformation describe-stacks --stack-name "$stack" \
      --query 'Stacks[0].Outputs[].OutputKey' --output text | tr '\t' '\n' | sort
  } > "$dir/$stack.spec.txt"
  {
    echo "# $stack"
    echo "recorded-at: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    awsq cloudformation describe-stacks --stack-name "$stack" \
      --query 'Stacks[0].[StackId, CreationTime, LastUpdatedTime]' --output text
    echo "## outputs"
    awsq cloudformation describe-stacks --stack-name "$stack" \
      --query 'Stacks[0].Outputs[].[OutputKey, OutputValue]' --output text | sort
    echo "## physical ids"
    awsq cloudformation list-stack-resources --stack-name "$stack" \
      --query 'StackResourceSummaries[].[LogicalResourceId, PhysicalResourceId]' --output text | sort
  } > "$dir/$stack.instance.txt"
done
(( recorded > 0 )) || die "沒有任何 ticket-* stack，無從記錄"

# 應用版本：經 ALB 讀 X-App-Version（映像 digest 前 12 碼），確認重建後跑的是同一個映像
if stack_exists "$APP_STACK" && command -v curl >/dev/null 2>&1; then
  url="$(stack_output "$APP_STACK" AppUrl)"
  version="$(curl -fsS -D - -o /dev/null --max-time 10 "$url/health" | tr -d '\r' | sed -n 's/^[Xx]-[Aa]pp-[Vv]ersion: //p')"
  echo "app-version: ${version:-讀不到（確認自己的 IP 在 AllowedCidr 內）}" >> "$dir/$APP_STACK.spec.txt"
fi

echo "已記錄 $recorded 個 stack：$dir"
