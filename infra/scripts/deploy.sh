#!/usr/bin/env bash
# 部署（建立或更新）一個 stack。
# 用法：./deploy.sh <base|data|app|loadgen> [Key=Value …]
#   Key=Value 為 CloudFormation 參數覆寫；更新時沒給的參數沿用上次的值。
#   EXPERIMENT 環境變數設定 Experiment 標籤（建立時預設 dev，更新時沒設就沿用）。
# 例：./deploy.sh base AllowedCidr=203.0.113.10/32
#     ./deploy.sh app MinSize=2 DesiredCapacity=2 MaxSize=2
source "$(dirname "$0")/lib.sh"
need aws

target="${1:-}"
case "$target" in
  base|data|app|loadgen) shift ;;
  *) die "用法：deploy.sh <base|data|app|loadgen> [Key=Value …]" ;;
esac
stack="ticket-$target"
overrides=("$@")

# ${overrides[@]+…}：沒有參數時，bash 4.4 以前（含 macOS 內建的 3.2）在 set -u 下展開空陣列會中止
has_param() {
  local kv
  for kv in ${overrides[@]+"${overrides[@]}"}; do [[ "$kv" == "$1="* ]] && return 0; done
  return 1
}

secret_exists() {
  aws ssm get-parameter --name "$1" >/dev/null 2>&1 || die "缺少 $1，請先執行 ./init-secrets.sh"
}

# 第一次建立失敗會停在 ROLLBACK_COMPLETE，此時裡面沒有資源，刪掉才能重建
status="$(stack_status "$stack")"
if [[ "$status" == ROLLBACK_COMPLETE ]]; then
  echo "$stack 停在 ROLLBACK_COMPLETE（上次建立失敗），先刪除再重建"
  delete_stack "$stack"
  status=""
fi
creating=0
[[ -z "$status" ]] && creating=1

experiment="${EXPERIMENT:-}"
[[ -z "$experiment" && $creating == 1 ]] && experiment=dev
tag_args=()
if [[ -n "$experiment" ]]; then
  has_param Experiment || overrides+=("Experiment=$experiment")
  tag_args=(--tags "Project=$PROJECT" "Experiment=$experiment")
fi

case "$target" in
  base)
    if [[ $creating == 1 ]] && ! has_param AllowedCidr; then
      need curl
      ip="$(curl -fsS https://checkip.amazonaws.com | tr -d '\r\n ')"
      [[ -n "$ip" ]] || die "查不到目前的公有 IP，請以 AllowedCidr=x.x.x.x/32 指定"
      echo "AllowedCidr 未指定，使用目前的公有 IP：$ip/32"
      overrides+=("AllowedCidr=$ip/32")
    fi
    ;;

  data)
    secret_exists /ticket-demo/db-password
    if [[ $creating == 1 ]] && ! has_param EngineVersion; then
      class="db.t4g.micro"
      for kv in ${overrides[@]+"${overrides[@]}"}; do [[ "$kv" == DbInstanceClass=* ]] && class="${kv#DbInstanceClass=}"; done
      # 找出這個型號可用的最新 18.x；沒有就提示改用 db.t4g.small（規格書第 11.2 節）
      # 依「主版本.小版本」逐段數字排序（macOS 的 sort 沒有 -V）
      version="$(awsq rds describe-orderable-db-instance-options --engine postgres --db-instance-class "$class" \
        --query "OrderableDBInstanceOptions[?starts_with(EngineVersion, '18.')].EngineVersion" --output text \
        | tr '\t' '\n' | grep . | sort -u -t. -k1,1n -k2,2n | tail -n 1)"
      [[ -n "$version" ]] || die "$class 沒有可用的 PostgreSQL 18；可改用 ./deploy.sh data DbInstanceClass=db.t4g.small"
      echo "$class 可用的 PostgreSQL 18 最新小版本：$version"
      overrides+=("EngineVersion=$version")
    fi
    ;;

  app)
    for name in /ticket-demo/db-password /ticket-demo/webhook-secret /ticket-demo/admin-password; do
      secret_exists "$name"
    done
    if [[ $creating == 1 ]] && ! has_param ImageUri; then
      [[ -f "$STATE_DIR/image-uri" ]] || die "沒有 ImageUri，請先執行 ./build-push.sh 或以 ImageUri=... 指定"
      overrides+=("ImageUri=$(cat "$STATE_DIR/image-uri")")
    fi
    # 有網域時，憑證與網域資訊從 ticket-base 帶過來
    for key in CertificateArn DomainName HostedZoneId; do
      has_param "$key" || overrides+=("$key=$(stack_output "$BASE_STACK" "$key")")
    done
    ;;

  loadgen)
    secret_exists /ticket-demo/admin-password
    secret_exists /ticket-demo/load-user-password
    bucket="$(stack_output "$BASE_STACK" ResultsBucketName)"
    [[ -n "$bucket" ]] || die "讀不到 $BASE_STACK 的 ResultsBucketName"
    echo "上傳 load-test/ 到 s3://$bucket/load-test/"
    aws s3 sync "$(native_path "$ROOT_DIR/load-test")" "s3://$bucket/load-test/" \
      --exclude "results/*" --delete --only-show-errors
    ;;
esac

echo "部署 $stack …"
deploy_args=(
  --stack-name "$stack"
  --template-file "$(native_path "$TEMPLATES_DIR/$target.yaml")"
  --capabilities CAPABILITY_IAM
  --no-fail-on-empty-changeset
)
[[ ${#overrides[@]} -gt 0 ]] && deploy_args+=(--parameter-overrides "${overrides[@]}")
[[ ${#tag_args[@]} -gt 0 ]] && deploy_args+=("${tag_args[@]}")
if ! aws cloudformation deploy "${deploy_args[@]}"; then
  show_stack_failures "$stack"
  die "$stack 部署失敗"
fi

case "$target" in
  app)
    tg="$(stack_output "$APP_STACK" TargetGroupArn)"
    url="$(stack_output "$APP_STACK" AppUrl)"
    echo "等待 target 健康檢查通過（最多約 10 分鐘）…"
    if ! aws elbv2 wait target-in-service --target-group-arn "$tg"; then
      aws elbv2 describe-target-health --target-group-arn "$tg" --output table || true
      die "target 沒有通過健康檢查；可用 Session Manager 連進節點看 /var/log/ticket-user-data.log 與 docker logs"
    fi
    echo "應用網址：$url"
    if command -v curl >/dev/null 2>&1; then
      echo "GET $url/health → $(curl -fsS --max-time 10 "$url/health" || echo '連不到（確認自己的 IP 在 AllowedCidr 內）')"
    fi
    echo "儀表板：https://$AWS_REGION.console.aws.amazon.com/cloudwatch/home?region=$AWS_REGION#dashboards/dashboard/ticket-demo"
    ;;
  loadgen)
    echo "連線：$(stack_output "$LOADGEN_STACK" Connect)"
    echo "連進去後：sudo -i; cd /opt/load-test; ./run-k6.sh setup-data.js; …; ticket-upload-results"
    ;;
esac
