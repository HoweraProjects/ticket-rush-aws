#!/usr/bin/env bash
# 預先擴容：開賣前把 ASG 的 Min（與 Desired）提高到 PRESCALE_MIN（預設 3），窗口結束後把 Min 還原，
# 之後由 target tracking 逐步縮回（規格書第 12.4 節）。
# 用法：./prescale.sh <開始> <結束>     時間為 UTC ISO 8601，例如 2026-11-01T12:00:00Z
#       ./prescale.sh --clear           刪除本腳本建立的排程
source "$(dirname "$0")/lib.sh"
need aws

ACTION_UP=ticket-prescale-up
ACTION_DOWN=ticket-prescale-down
asg="$(stack_output "$APP_STACK" AutoScalingGroupName)"
[[ -n "$asg" ]] || die "讀不到 $APP_STACK 的 AutoScalingGroupName"

if [[ "${1:-}" == "--clear" ]]; then
  aws autoscaling batch-delete-scheduled-action --auto-scaling-group-name "$asg" \
    --scheduled-action-names "$ACTION_UP" "$ACTION_DOWN" >/dev/null
  echo "已刪除排程"
  exit 0
fi

start="${1:-}"
end="${2:-}"
[[ -n "$start" && -n "$end" ]] || die "用法：prescale.sh <開始> <結束>（UTC，例如 2026-11-01T12:00:00Z）"
# GNU date（Linux、Git Bash）用 -d；macOS 的 BSD date 用 -j -f
to_epoch() {
  date -u -d "$1" +%s 2>/dev/null || date -u -j -f '%Y-%m-%dT%H:%M:%SZ' "$1" +%s 2>/dev/null
}
start_epoch="$(to_epoch "$start")" || die "看不懂開始時間：$start（格式 2026-11-01T12:00:00Z）"
end_epoch="$(to_epoch "$end")" || die "看不懂結束時間：$end（格式 2026-11-01T12:00:00Z）"
(( start_epoch > $(date -u +%s) )) || die "開始時間必須在未來"
(( end_epoch > start_epoch )) || die "結束時間必須晚於開始時間"

prescale_min="${PRESCALE_MIN:-3}"
read -r orig_min max_size < <(awsq autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$asg" \
  --query 'AutoScalingGroups[0].[MinSize, MaxSize]' --output text)
(( prescale_min <= max_size )) || die "PRESCALE_MIN=$prescale_min 大於 ASG 的 Max=$max_size"

aws autoscaling put-scheduled-update-group-action --auto-scaling-group-name "$asg" \
  --scheduled-action-name "$ACTION_UP" --start-time "$start" \
  --min-size "$prescale_min" --desired-capacity "$prescale_min"
aws autoscaling put-scheduled-update-group-action --auto-scaling-group-name "$asg" \
  --scheduled-action-name "$ACTION_DOWN" --start-time "$end" \
  --min-size "$orig_min"

echo "已排程：$start Min/Desired → $prescale_min；$end Min → $orig_min（之後由 target tracking 縮回）"
aws autoscaling describe-scheduled-actions --auto-scaling-group-name "$asg" \
  --query 'ScheduledUpdateGroupActions[].[ScheduledActionName, StartTime, MinSize, DesiredCapacity]' --output table
