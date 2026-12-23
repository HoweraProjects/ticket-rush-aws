#!/usr/bin/env bash
# 換版：更新 ticket-app 的 ImageUri，再以 instance refresh 逐台換新（先開新的、健康後才關舊的）。
# 用法：./update-app.sh <sha256:… | 完整 ImageUri>
#       ./update-app.sh            沿用 infra/.state/image-uri（build-push.sh 最近一次的結果）
source "$(dirname "$0")/lib.sh"
need aws

arg="${1:-}"
if [[ -z "$arg" ]]; then
  [[ -f "$STATE_DIR/image-uri" ]] || die "用法：update-app.sh <sha256:… | ImageUri>"
  image_uri="$(cat "$STATE_DIR/image-uri")"
elif [[ "$arg" == sha256:* ]]; then
  image_uri="$(stack_output "$BASE_STACK" RepositoryUri)@$arg"
else
  image_uri="$arg"
fi
stack_exists "$APP_STACK" || die "$APP_STACK 不存在，請先 ./deploy.sh app"

"$SCRIPTS_DIR/deploy.sh" app "ImageUri=$image_uri"

asg="$(stack_output "$APP_STACK" AutoScalingGroupName)"
refresh_id="$(awsq autoscaling start-instance-refresh --auto-scaling-group-name "$asg" --strategy Rolling \
  --preferences '{"MinHealthyPercentage":100,"MaxHealthyPercentage":200,"InstanceWarmup":120,"SkipMatching":true}' \
  --query InstanceRefreshId --output text)"
echo "instance refresh 已開始：$refresh_id"

while true; do
  read -r state percent < <(awsq autoscaling describe-instance-refreshes --auto-scaling-group-name "$asg" \
    --instance-refresh-ids "$refresh_id" --query 'InstanceRefreshes[0].[Status, PercentageComplete]' --output text)
  echo "$(date +%H:%M:%S) $state ${percent:-0}%"
  case "$state" in
    Successful) break ;;
    Failed|Cancelled|RollbackSuccessful|RollbackFailed) die "instance refresh 結束於 $state" ;;
  esac
  sleep 15
done
echo "換版完成：$image_uri"
