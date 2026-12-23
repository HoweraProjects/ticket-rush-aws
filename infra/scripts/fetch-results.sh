#!/usr/bin/env bash
# 從 S3 下載負載生成器上傳的壓測結果到 load-test/results/aws/。
# 用法：./fetch-results.sh
source "$(dirname "$0")/lib.sh"
need aws

bucket="$(stack_output "$BASE_STACK" ResultsBucketName)"
[[ -n "$bucket" ]] || die "讀不到 $BASE_STACK 的 ResultsBucketName"
dest="$ROOT_DIR/load-test/results/aws"
mkdir -p "$dest"
aws s3 sync "s3://$bucket/results/" "$(native_path "$dest")" --only-show-errors
echo "已下載到 $dest"
find "$dest" -maxdepth 1 -type f | sort | tail -n 20
