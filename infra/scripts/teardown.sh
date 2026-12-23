#!/usr/bin/env bash
# 清除：先刪 ASG 的排程動作，再依 loadgen → app → data 的順序刪除 stack。
# 用法：./teardown.sh            刪除 loadgen、app、data（保留 ticket-base）
#       ./teardown.sh --all      連 ticket-base 一起刪（ECR 映像、S3 壓測結果、日誌都會刪除）
#       加上 --yes 不再確認
# 刪除後請執行 ./scan-leftovers.sh 確認沒有殘留。
source "$(dirname "$0")/lib.sh"
need aws

all=0
yes=0
for arg in "$@"; do
  case "$arg" in
    --all) all=1 ;;
    --yes) yes=1 ;;
    *) die "用法：teardown.sh [--all] [--yes]" ;;
  esac
done

stacks=("$LOADGEN_STACK" "$APP_STACK" "$DATA_STACK")
[[ $all == 1 ]] && stacks+=("$BASE_STACK")

if [[ $yes != 1 ]]; then
  echo "將在 $AWS_REGION 刪除：${stacks[*]}"
  [[ $all == 1 ]] && echo "（含 ECR 映像、S3 壓測結果與 CloudWatch 日誌，無法復原）"
  read -r -p "確定？輸入 yes 繼續：" answer
  [[ "$answer" == yes ]] || die "已取消"
fi

# 排程動作不屬於 CloudFormation，先刪掉，避免刪除途中又觸發擴容
if stack_exists "$APP_STACK"; then
  asg="$(stack_output "$APP_STACK" AutoScalingGroupName)"
  if [[ -n "$asg" ]]; then
    names="$(awsq autoscaling describe-scheduled-actions --auto-scaling-group-name "$asg" \
      --query 'ScheduledUpdateGroupActions[].ScheduledActionName' --output text)"
    if [[ -n "$names" ]]; then
      # shellcheck disable=SC2086  # 名稱以空白或 tab 分隔，刻意拆開
      aws autoscaling batch-delete-scheduled-action --auto-scaling-group-name "$asg" \
        --scheduled-action-names $names >/dev/null
      echo "已刪除排程動作：$names"
    fi
  fi
fi

delete_stack "$LOADGEN_STACK"
delete_stack "$APP_STACK"
delete_stack "$DATA_STACK"

if [[ $all == 1 ]]; then
  if stack_exists "$BASE_STACK"; then
    bucket="$(stack_output "$BASE_STACK" ResultsBucketName)"
    if [[ -n "$bucket" ]]; then
      echo "清空 s3://$bucket …"
      aws s3 rm "s3://$bucket" --recursive --only-show-errors
    fi
  fi
  delete_stack "$BASE_STACK"
fi

echo "完成。接著執行 ./scan-leftovers.sh 確認沒有殘留資源。"
