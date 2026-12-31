#!/usr/bin/env bash
# kb ECS 引导脚本（幂等，可反复跑）：环境检查 → 镜像 → 容器 → app.env 门禁 → systemd → 冒烟
# 前置：文件已由 deploy/upload.sh 落到 /opt/kb
set -uo pipefail
cd /opt/kb || { echo '!! 文件不在 /opt/kb，先在开发机跑 deploy/upload.sh'; exit 1; }

log() { echo -e "\n== [kb-setup] $* =="; }
die() { echo "!! $*" >&2; exit 1; }

# 1. docker + compose 插件
if ! command -v docker >/dev/null 2>&1; then
  log "安装 docker"
  (apt-get update -y && apt-get install -y docker.io docker-compose-v2) \
    || (yum install -y docker docker-compose-plugin) \
    || die "docker 自动安装失败，请按 deploy/README.md 步骤 0 手动装"
  systemctl enable --now docker
fi
docker compose version >/dev/null 2>&1 || die "缺 docker compose 插件（README 步骤 0）"

# 2. JDK 21（不自动装——版本/来源按 README 步骤 0 的三步走纪律来）
if ! command -v java >/dev/null 2>&1 || ! java -version 2>&1 | grep -q '"21'; then
  die "需要 JDK 21：按 README 步骤 0 装（Adoptium temurin，验 sha256），装好重跑本脚本"
fi

# 3. swap（没有才建，2G 机兜底大文档峰值）
if [ -z "$(swapon --show)" ]; then
  log "配 2G swap"
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

# 4. 镜像（本机已有就跳过；mysql 拉不动走 daocloud；minio 优先吃 upload.sh 传来的 tar）
docker image inspect mysql:8.4 >/dev/null 2>&1 || {
  log "拉 mysql:8.4"
  docker pull mysql:8.4 \
    || { docker pull docker.m.daocloud.io/library/mysql:8.4 \
         && docker tag docker.m.daocloud.io/library/mysql:8.4 mysql:8.4; } \
    || die "mysql:8.4 拉取失败（配 registry mirror 后重跑）"
}
docker image inspect minio:RELEASE.2025-07-23T15-54-02Z-local >/dev/null 2>&1 || {
  if [ -f /tmp/minio-local.tar.gz ]; then
    log "导入 minio 镜像（upload.sh 传来的 tar）"
    gunzip -c /tmp/minio-local.tar.gz | docker load || die "minio 镜像导入失败"
  else
    log "本机无 minio 镜像也无 tar，试 quay 直拉后 retag"
    docker pull quay.io/minio/minio:RELEASE.2025-07-23T15-54-02Z \
      && docker tag quay.io/minio/minio:RELEASE.2025-07-23T15-54-02Z minio:RELEASE.2025-07-23T15-54-02Z-local \
      || die "minio 镜像拿不到：在开发机跑 deploy/upload.sh（含 docker save 上传）"
  fi
}

# 5. 起容器并等 healthy（mysql 首次初始化约 30s）
log "docker compose up"
docker compose up -d
m=""; n=""
for i in $(seq 1 24); do
  m=$(docker inspect -f '{{.State.Health.Status}}' kb-mysql 2>/dev/null || echo starting)
  n=$(docker inspect -f '{{.State.Health.Status}}' kb-minio 2>/dev/null || echo starting)
  [ "$m" = healthy ] && [ "$n" = healthy ] && break
  sleep 5
done
[ "$m" = healthy ] && [ "$n" = healthy ] || die "容器未就绪 mysql=$m minio=$n：docker compose logs 排查后重跑"

# 6. app.env 门禁（没填 key 绝不起应用——起也是连不上白转）
[ -f app.env ] || cp app.env.example app.env
missing=()
for k in SILICONFLOW_API_KEY SILICONFLOW_RERANK_KEY ZHIPU_API_KEY MILVUS_TOKEN; do
  grep -q "^${k}=." app.env || missing+=("$k")
done
[ ${#missing[@]} -eq 0 ] || die "app.env 缺 key：${missing[*]} —— vim /opt/kb/app.env 填好后重跑本脚本"
chmod 600 app.env

# 7. systemd 起应用 + 冒烟
log "安装并启动 kb-app 服务"
cp kb-app.service /etc/systemd/system/kb-app.service
systemctl daemon-reload
systemctl enable kb-app >/dev/null 2>&1
systemctl restart kb-app
ok=""
for i in $(seq 1 20); do
  sleep 3
  curl -sf 'http://localhost:8080/api/search?q=rag' >/dev/null 2>&1 && { ok=1; break; }
done
if [ -z "$ok" ]; then
  journalctl -u kb-app -n 50 --no-pager
  die "应用未就绪（上面是最后 50 行日志）"
fi
echo "✓ 全链路通（MySQL+Milvus+rerank）：$(curl -s 'http://localhost:8080/api/search?q=rag' | head -c 80)..."
echo "✓ 部署完成。跟日志：journalctl -u kb-app -f；界面：http://<本机IP>:8080/"
