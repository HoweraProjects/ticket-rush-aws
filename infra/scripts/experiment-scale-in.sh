#!/usr/bin/env bash
# 節點移除實驗（規格書第 12.5 節 TC-08 與 C12）：在持續負載中移除一台應用節點，逐秒記錄 ASG 與 ALB 的狀態變化。
# 用法：./experiment-scale-in.sh graceful [instance-id]   經 Auto Scaling 終止：先從 ALB 移除（draining 30 秒）再關機
#       ./experiment-scale-in.sh abrupt [instance-id]     直接終止 EC2：模擬主機故障，進行中的請求會中斷
# 沒指定 instance-id 時選第一台 InService 的節點。執行前先在壓測機跑 sustained.js，展示控制台點選對應步驟；
# 結束後看 k6 的 technical_failures、控制台的對帳與事件時間線。紀錄存到 infra/experiment-records/。
source "$(dirname "$0")/lib.sh"
need aws

mode="${1:-}"
case "$mode" in
  graceful|abrupt) ;;
  *) die "用法：experiment-scale-in.sh <graceful|abrupt> [instance-id]" ;;
esac

asg="$(stack_output "$APP_STACK" AutoScalingGroupName)"
tg="$(stack_output "$APP_STACK" TargetGroupArn)"
[[ -n "$asg" && -n "$tg" ]] || die "讀不到 $APP_STACK 的 AutoScalingGroupName／TargetGroupArn"

instance="${2:-}"
if [[ -z "$instance" ]]; then
  instance="$(awsq autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$asg" \
    --query "AutoScalingGroups[0].Instances[?LifecycleState=='InService'] | [0].InstanceId" --output text)"
fi
[[ -n "$instance" ]] || die "找不到 InService 的節點"

mkdir -p "$INFRA_DIR/experiment-records"
record="$INFRA_DIR/experiment-records/scale-in-$mode-$(date -u +%Y%m%dT%H%M%SZ).txt"
note() { printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" | tee -a "$record"; }

group_state() {
  awsq autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$asg" \
    --query "AutoScalingGroups[0].[DesiredCapacity, length(Instances[?LifecycleState=='InService'])]" --output text \
    | tr '\t' ' '
}

target_state() {
  local state
  state="$(awsq elbv2 describe-target-health --target-group-arn "$tg" \
    --query "TargetHealthDescriptions[?Target.Id=='$1'] | [0].TargetHealth.State" --output text)"
  printf '%s' "${state:-已不在 target group}"
}

healthy_count() {
  awsq elbv2 describe-target-health --target-group-arn "$tg" \
    --query "length(TargetHealthDescriptions[?TargetHealth.State=='healthy'])" --output text
}

read -r desired min < <(awsq autoscaling describe-auto-scaling-groups --auto-scaling-group-names "$asg" \
  --query 'AutoScalingGroups[0].[DesiredCapacity, MinSize]' --output text)
note "實驗開始：${mode}，節點 ${instance}，ASG ${asg}（desired ${desired}、min ${min}）"
note "移除前：ALB 健康 $(healthy_count) 台；$instance 狀態 $(target_state "$instance")"

if [[ $mode == graceful ]]; then
  if (( desired > min )); then
    aws autoscaling terminate-instance-in-auto-scaling-group --instance-id "$instance" \
      --should-decrement-desired-capacity >/dev/null
    note "已要求 Auto Scaling 終止並把 desired 減 1（縮容，不補新節點）"
  else
    aws autoscaling terminate-instance-in-auto-scaling-group --instance-id "$instance" \
      --no-should-decrement-desired-capacity >/dev/null
    note "desired 已等於 min，改為終止後由 Auto Scaling 補一台新的（替換）"
  fi
else
  aws ec2 terminate-instances --instance-ids "$instance" >/dev/null
  note "已直接終止 EC2（不經 Auto Scaling 的移除流程）"
fi

# 每 5 秒記錄一次，直到該節點離開 target group 且 ALB 健康台數回到 desired，最多 15 分鐘
last=""
for _ in $(seq 1 180); do
  sleep 5
  read -r now_desired in_service < <(group_state)
  state="$(target_state "$instance")"
  healthy="$(healthy_count)"
  line="desired ${now_desired}、InService ${in_service}、ALB 健康 ${healthy}；${instance}：${state}"
  if [[ "$line" != "$last" ]]; then
    note "$line"
    last="$line"
  fi
  if [[ "$state" == "已不在 target group" && "$healthy" == "$now_desired" ]]; then
    note "結束：$instance 已移除，ALB 健康台數等於 desired"
    break
  fi
done

echo
echo "紀錄：$record"
echo "接著確認：k6 的 technical_failures、展示控制台的對帳（應為 0）與事件時間線；下載控制台紀錄一併保存。"
