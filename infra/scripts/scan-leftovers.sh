#!/usr/bin/env bash
# 掃描殘留資源，結果存到 infra/scan-results/。
#   1. 各區域帶 Project=ticket-demo 標籤的資源（標籤 API 可能還會列出剛刪除的資源幾分鐘）
#   2. 部署區域內所有會計費的資源，不論標籤：CloudFormation stack、EC2、ELB、target group、RDS、
#      RDS 快照與保留的自動備份、EBS 磁碟與快照、彈性 IP、NAT Gateway
# 用法：./scan-leftovers.sh
#       ALL_REGIONS=1 ./scan-leftovers.sh   第 2 項也掃描所有區域（較慢）
source "$(dirname "$0")/lib.sh"
need aws

mkdir -p "$INFRA_DIR/scan-results"
out="$INFRA_DIR/scan-results/scan-$(date -u +%Y%m%dT%H%M%SZ).txt"
found=0

report() {  # 標題 指令輸出
  local title="$1" body="$2"
  if [[ -n "$body" ]]; then
    found=$((found + $(printf '%s\n' "$body" | grep -c .)))
    printf '[有] %s\n%s\n' "$title" "$(printf '%s\n' "$body" | sed 's/^/    /')"
  else
    printf '[無] %s\n' "$title"
  fi
}

scan_region_details() {
  local r="$1"
  echo "== ${r}：會計費的資源 =="
  report "CloudFormation stack（ticket-*）" "$(awsq cloudformation list-stacks --region "$r" \
    --query "StackSummaries[?starts_with(StackName, 'ticket-') && StackStatus != 'DELETE_COMPLETE'].[StackName, StackStatus]" --output text)"
  report "EC2 執行個體（未終止）" "$(awsq ec2 describe-instances --region "$r" \
    --filters Name=instance-state-name,Values=pending,running,stopping,stopped \
    --query 'Reservations[].Instances[].[InstanceId, InstanceType, State.Name]' --output text)"
  report "負載平衡器" "$(awsq elbv2 describe-load-balancers --region "$r" \
    --query 'LoadBalancers[].[LoadBalancerName, State.Code]' --output text)"
  report "Target group" "$(awsq elbv2 describe-target-groups --region "$r" \
    --query 'TargetGroups[].TargetGroupName' --output text | tr '\t' '\n')"
  report "RDS 執行個體" "$(awsq rds describe-db-instances --region "$r" \
    --query 'DBInstances[].[DBInstanceIdentifier, DBInstanceStatus]' --output text)"
  report "RDS 快照" "$(awsq rds describe-db-snapshots --region "$r" \
    --query 'DBSnapshots[].[DBSnapshotIdentifier, SnapshotType, Status]' --output text)"
  report "RDS 保留的自動備份" "$(awsq rds describe-db-instance-automated-backups --region "$r" \
    --query 'DBInstanceAutomatedBackups[].[DBInstanceIdentifier, Status]' --output text)"
  report "EBS 磁碟" "$(awsq ec2 describe-volumes --region "$r" \
    --query 'Volumes[].[VolumeId, State, Size]' --output text)"
  report "EBS 快照（自己擁有）" "$(awsq ec2 describe-snapshots --region "$r" --owner-ids self \
    --query 'Snapshots[].[SnapshotId, VolumeSize, StartTime]' --output text)"
  report "彈性 IP" "$(awsq ec2 describe-addresses --region "$r" \
    --query 'Addresses[].[PublicIp, AllocationId, AssociationId]' --output text)"
  report "NAT Gateway" "$(awsq ec2 describe-nat-gateways --region "$r" \
    --filter Name=state,Values=pending,available \
    --query 'NatGateways[].[NatGatewayId, State]' --output text)"
}

{
  echo "掃描時間（UTC）：$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "帳號：$(awsq sts get-caller-identity --query Account --output text)"
  echo

  regions="$(awsq ec2 describe-regions --query 'Regions[].RegionName' --output text | tr '\t' '\n' | sort)"
  echo "== 各區域帶 Project=$PROJECT 標籤的資源 =="
  for r in $regions; do
    report "$r" "$(awsq resourcegroupstaggingapi get-resources --region "$r" \
      --tag-filters "Key=Project,Values=$PROJECT" \
      --query 'ResourceTagMappingList[].ResourceARN' --output text | tr '\t' '\n')"
  done
  echo

  if [[ "${ALL_REGIONS:-0}" == 1 ]]; then
    for r in $regions; do scan_region_details "$r"; echo; done
  else
    scan_region_details "$AWS_REGION"
    echo
  fi

  if [[ $found == 0 ]]; then
    echo "結果：沒有發現殘留資源"
  else
    echo "結果：共 $found 項。ticket-base 仍在時，VPC 相關、ECR、S3、日誌群組屬於預期保留；其餘請確認後刪除"
  fi
} | tee "$out"

echo "已存檔：$out"
