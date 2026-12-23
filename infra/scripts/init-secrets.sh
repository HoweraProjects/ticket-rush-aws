#!/usr/bin/env bash
# 產生並寫入 Parameter Store 的 SecureString（已存在就跳過），不在畫面上顯示任何值。
#   /ticket-demo/db-password         RDS 主帳號密碼
#   /ticket-demo/webhook-secret      模擬金流 webhook 的 HMAC 金鑰
#   /ticket-demo/admin-password      管理者 admin 的初始密碼
#   /ticket-demo/load-user-password  壓測帳號（load0001…）共用密碼
# 用法：./init-secrets.sh
source "$(dirname "$0")/lib.sh"
need aws

# 只用英數字，RDS 密碼與 Docker env 檔都不必處理特殊字元
generate() {
  head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c1-32
}

for name in "${SECRET_NAMES[@]}"; do
  if aws ssm get-parameter --name "$name" >/dev/null 2>&1; then
    echo "已存在：$name"
    continue
  fi
  aws ssm put-parameter --name "$name" --type SecureString --value "$(generate)" \
    --tags "Key=Project,Value=$PROJECT" >/dev/null
  echo "已建立：$name"
done

cat <<'EOF'

需要時以下列指令讀取（例如登入管理頁）：
  aws ssm get-parameter --name /ticket-demo/admin-password --with-decryption --query Parameter.Value --output text
EOF
