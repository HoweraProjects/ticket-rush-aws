#!/usr/bin/env bash
# 比對兩次 record-deployment.sh 的紀錄（規格書第 12.5 節 TC-09）：只比重建後應該相同的 spec，
# 實體 ID 與時間本來就會不同，不列入比較。全部相同時結束碼為 0，有差異時為 1。
# 用法：./compare-deployments.sh <標籤A> <標籤B>
source "$(dirname "$0")/lib.sh"

a="${1:-}"
b="${2:-}"
[[ -n "$a" && -n "$b" ]] || die "用法：compare-deployments.sh <標籤A> <標籤B>"
dir_a="$INFRA_DIR/deployment-records/$a"
dir_b="$INFRA_DIR/deployment-records/$b"
[[ -d "$dir_a" ]] || die "找不到 $dir_a"
[[ -d "$dir_b" ]] || die "找不到 $dir_b"

# 只用 bash 3.2 也有的語法（macOS 內建的 bash 是 3.2，沒有 mapfile）
shopt -s nullglob
names=""
for file in "$dir_a"/*.spec.txt "$dir_b"/*.spec.txt; do
  names="$names$(basename "$file")"$'\n'
done
[[ -n "$names" ]] || die "兩次紀錄裡都沒有 *.spec.txt"

different=0
while IFS= read -r name; do
  if [[ ! -f "$dir_a/$name" || ! -f "$dir_b/$name" ]]; then
    echo "[不同] ${name%.spec.txt}：只出現在其中一次紀錄"
    different=1
  elif diff -u "$dir_a/$name" "$dir_b/$name" > /dev/null; then
    echo "[相同] ${name%.spec.txt}"
  else
    echo "[不同] ${name%.spec.txt}"
    diff -u -L "$a" -L "$b" "$dir_a/$name" "$dir_b/$name" | sed 's/^/    /' || true
    different=1
  fi
done < <(printf '%s' "$names" | sort -u)

if [[ $different == 0 ]]; then
  echo "結果：兩次部署的範本、參數、資源與輸出鍵都相同，沒有漂移差異"
else
  echo "結果：有差異，請在報告中說明原因（例如刻意改了參數）"
fi
exit "$different"
