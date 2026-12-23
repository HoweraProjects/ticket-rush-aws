#!/usr/bin/env bash
# shellcheck disable=SC2034  # 變數供 source 本檔的腳本使用
# infra/scripts 共用的設定與函式，由其他腳本 source。
# 在 Windows 請用 Git Bash 執行這些腳本。
set -euo pipefail

export AWS_REGION="${AWS_REGION:-ap-northeast-1}"
export AWS_DEFAULT_REGION="$AWS_REGION"
export AWS_PAGER=""
# Windows 版 AWS CLI 預設用系統編碼讀檔，範本含中文，要指定 UTF-8
export AWS_CLI_FILE_ENCODING=UTF-8
# Git Bash 會把 /ticket-demo/db-password 這類參數改寫成 Windows 路徑，關掉這個行為
export MSYS_NO_PATHCONV=1

PROJECT=ticket-demo
BASE_STACK=ticket-base
DATA_STACK=ticket-data
APP_STACK=ticket-app
LOADGEN_STACK=ticket-loadgen
SECRET_NAMES=(
  /ticket-demo/db-password
  /ticket-demo/webhook-secret
  /ticket-demo/admin-password
  /ticket-demo/load-user-password
)

SCRIPTS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INFRA_DIR="$(dirname "$SCRIPTS_DIR")"
ROOT_DIR="$(dirname "$INFRA_DIR")"
TEMPLATES_DIR="$INFRA_DIR/cloudformation"
# 本機狀態（例如最近一次推送的映像），不進版控
STATE_DIR="$INFRA_DIR/.state"

die() { echo "錯誤：$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "找不到 $1，請先安裝"; }

# 交給 Windows 原生程式（aws.exe、docker.exe）的路徑要轉成 C:/... 形式
native_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s\n' "$1"; fi
}

# Windows 版 AWS CLI 的文字輸出帶 \r；"None" 代表沒有值
awsq() {
  local out
  out="$(aws "$@" | tr -d '\r')"
  [[ "$out" == "None" ]] && out=""
  # 保留結尾換行，read 才不會因為讀到 EOF 而回傳失敗
  printf '%s\n' "$out"
}

stack_exists() {
  aws cloudformation describe-stacks --stack-name "$1" >/dev/null 2>&1
}

stack_status() {
  awsq cloudformation describe-stacks --stack-name "$1" --query 'Stacks[0].StackStatus' --output text 2>/dev/null || true
}

stack_output() {
  awsq cloudformation describe-stacks --stack-name "$1" \
    --query "Stacks[0].Outputs[?OutputKey=='$2'].OutputValue | [0]" --output text
}

# 列出 stack 失敗的事件，方便看出是哪個資源出錯
show_stack_failures() {
  aws cloudformation describe-stack-events --stack-name "$1" \
    --query "StackEvents[?contains(ResourceStatus, 'FAILED')] | [0:10].[Timestamp, LogicalResourceId, ResourceStatusReason]" \
    --output table || true
}

delete_stack() {
  local stack="$1"
  if ! stack_exists "$stack"; then
    echo "$stack 不存在，略過"
    return 0
  fi
  echo "刪除 $stack …"
  aws cloudformation delete-stack --stack-name "$stack"
  if ! aws cloudformation wait stack-delete-complete --stack-name "$stack"; then
    show_stack_failures "$stack"
    die "$stack 刪除失敗"
  fi
  echo "$stack 已刪除"
}
