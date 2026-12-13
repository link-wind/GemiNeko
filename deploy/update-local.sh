#!/usr/bin/env bash
# 本地服务器自动拉取 GHCR 预构建镜像并安全滚动更新（Pull-based CD，无需暴露公网 SSH）。
#
# 执行流程：
#   1. 文件锁防并发重入；
#   2. 拉取 api / worker / web 最新镜像；
#   3. 对比当前运行容器与最新镜像 ID，无变化则零打断静默退出；
#   4. 有变化时先确保基础设施健康，再执行一次性 Flyway 迁移（失败即中止、不换旧容器）；
#   5. 迁移成功后仅重建 api / worker / web，轮询健康检查。
#
# 手动触发或回滚示例：
#   ./deploy/update-local.sh
#   IMAGE_TAG=sha-34ab273 ./deploy/update-local.sh

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

COMPOSE_FILES=(
  -f compose.yaml
  -f deploy/compose.prod.yaml
  -f deploy/compose.ghcr.yaml
)
if [ -f deploy/compose.windows-vm.local ]; then
  COMPOSE_FILES+=(-f deploy/compose.windows-vm.local)
fi

# 可通过环境变量覆盖，默认检测 compose.prod.yaml 暴露在回环地址上的 web 入口
HEALTH_URL="${MANGASHELF_HEALTH_URL:-http://127.0.0.1:8080/api/v1/cinema/capabilities}"
HEALTH_WAIT_SECONDS="${MANGASHELF_HEALTH_WAIT_SECONDS:-90}"
LOCK_DIR="${TMPDIR:-/tmp}/mangashelf-auto-update.lock"

log() {
  printf '[%s] [mangashelf-update] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

# 跨平台锁（兼容 Linux / macOS / 群晖 NAS）
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  log "已有更新任务正在执行，本次跳过。"
  exit 0
fi
trap 'rmdir "$LOCK_DIR" 2>/dev/null || true' EXIT

# 由 Compose 解析 .env，避免执行其中的 Shell 字符，也保留命令行指定的版本。
compose_images="$(docker compose "${COMPOSE_FILES[@]}" --profile full config --images)"

container_image_id() {
  local svc="$1"
  local cid
  cid="$(docker compose "${COMPOSE_FILES[@]}" --profile full ps -q "$svc" 2>/dev/null || true)"
  if [ -z "$cid" ]; then
    echo ""
    return
  fi
  docker inspect --format '{{.Image}}' "$cid" 2>/dev/null || true
}

log "检查 API、Worker 和 Web 镜像"
docker compose "${COMPOSE_FILES[@]}" --profile full pull -q api worker web

CHANGED=0
release_revision=""
for svc in api worker web; do
  img="$(grep -E "^ghcr[.]io/[^ ]+-$svc:[^ ]+$" <<< "$compose_images" | sort -u || true)"
  if [ -z "$img" ] || [[ "$img" == *$'\n'* ]]; then
    log "错误：未能唯一确定 ${svc} 的 GHCR 镜像。"
    exit 1
  fi
  metadata="$(docker image inspect --format '{{.Id}} {{index .Config.Labels "org.opencontainers.image.revision"}}' "$img")"
  read -r pulled_id revision <<< "$metadata"
  if [[ ! "$revision" =~ ^[0-9a-f]{40}$ ]]; then
    log "错误：${svc} 镜像缺少有效的提交号，已停止更新。"
    exit 1
  fi
  if [[ "$img" == *:sha-* && "${img##*:sha-}" != "${revision:0:7}" ]]; then
    log "错误：${svc} 镜像标签与提交号不一致，已停止更新。"
    exit 1
  fi
  if [ -n "$release_revision" ] && [ "$release_revision" != "$revision" ]; then
    log "镜像发布尚未同步，已在迁移前停止更新。"
    exit 1
  fi
  release_revision="$revision"
  running_id="$(container_image_id "$svc")"
  if [ "$running_id" != "$pulled_id" ]; then
    log "检测到 ${svc} 镜像更新（运行中=${running_id:-未启动} -> 目标=${pulled_id}）"
    CHANGED=1
  fi
done

if [ "$CHANGED" -eq 0 ] && [ "${FORCE_UPDATE:-0}" != "1" ]; then
  log "所有服务均已是最新镜像，无需重启。"
  exit 0
fi

log "确保底层依赖（db / redis / rabbitmq / storage）正常运行……"
docker compose "${COMPOSE_FILES[@]}" up -d db redis rabbitmq storage

log "执行一次性 Flyway 数据库迁移（migrate）……"
docker compose "${COMPOSE_FILES[@]}" --profile multi run --rm --pull never migrate

log "迁移通过，更新 api / worker / web 容器……"
docker compose "${COMPOSE_FILES[@]}" --profile full up -d --no-build --no-deps api worker web

log "等待服务健康检查就绪（${HEALTH_URL}，超时 ${HEALTH_WAIT_SECONDS}s）……"
DEADLINE=$(( $(date +%s) + HEALTH_WAIT_SECONDS ))
READY=0
while [ "$(date +%s)" -lt "$DEADLINE" ]; do
  if curl -fsS --max-time 3 "$HEALTH_URL" >/dev/null 2>&1; then
    READY=1
    break
  fi
  sleep 2
done

if [ "$READY" -ne 1 ]; then
  log "错误：服务在 ${HEALTH_WAIT_SECONDS}s 内未通过健康检查，输出 api 最近日志："
  docker compose "${COMPOSE_FILES[@]}" --profile full logs --tail=60 api || true
  exit 1
fi

log "健康检查通过，自动更新完成（提交 ${release_revision}）。"
