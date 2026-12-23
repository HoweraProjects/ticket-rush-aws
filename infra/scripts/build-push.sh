#!/usr/bin/env bash
# 建置應用映像並推送到 ECR，輸出以 digest 指定的 ImageUri（也寫到 infra/.state/image-uri，deploy.sh app 會讀）。
# 用法：./build-push.sh            打包 jar → 建置 linux/amd64 映像（EC2 是 x86）→ 推送
#       ./build-push.sh --local    只在本機建置 ticket-demo:local（本機平台，Apple Silicon 上不必模擬），不需要 AWS
# 環境變數：SKIP_PACKAGE=1 略過 ./mvnw package；TAG 指定映像標籤（預設 UTC 時間）
source "$(dirname "$0")/lib.sh"
need docker

local_only=0
[[ "${1:-}" == "--local" ]] && local_only=1

cd "$ROOT_DIR"
if [[ "${SKIP_PACKAGE:-0}" != 1 ]]; then
  # mvnw 在 Git Bash 上要靠路徑轉換把 classpath 交給 java.exe，這裡恢復轉換
  (unset MSYS_NO_PATHCONV; ./mvnw -q -DskipTests package)
fi
ls target/ticket-demo-*.jar >/dev/null 2>&1 || die "找不到 target/ticket-demo-*.jar"

if [[ $local_only == 1 ]]; then
  docker buildx build --provenance=false --sbom=false -t ticket-demo:local --load .
  echo "已建置 ticket-demo:local"
  exit 0
fi

need aws
repo_uri="$(stack_output "$BASE_STACK" RepositoryUri)"
repo_name="$(stack_output "$BASE_STACK" RepositoryName)"
[[ -n "$repo_uri" ]] || die "讀不到 $BASE_STACK 的 RepositoryUri，請先 ./deploy.sh base"
tag="${TAG:-$(date -u +%Y%m%d-%H%M%S)}"

awsq ecr get-login-password | docker login --username AWS --password-stdin "${repo_uri%%/*}"
# 不產生 provenance／SBOM，推送單一平台的 manifest，digest 才單純
docker buildx build --platform linux/amd64 --provenance=false --sbom=false -t "$repo_uri:$tag" --push .

digest="$(awsq ecr describe-images --repository-name "$repo_name" --image-ids "imageTag=$tag" \
  --query 'imageDetails[0].imageDigest' --output text)"
[[ "$digest" == sha256:* ]] || die "讀不到 $tag 的 digest"

image_uri="$repo_uri@$digest"
mkdir -p "$STATE_DIR"
printf '%s\n' "$image_uri" > "$STATE_DIR/image-uri"
echo "標籤：$tag"
echo "ImageUri=$image_uri"
