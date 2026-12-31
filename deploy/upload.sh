#!/usr/bin/env bash
# 开发机（Git Bash）一键上传：jar + deploy 套件 + minio 镜像 → ECS /opt/kb，并自动跑服务器引导
# 用法：HOST=root@<ECS_IP> bash deploy/upload.sh
# 若停在「app.env 未填 key」：ssh $HOST 编辑 /opt/kb/app.env 填 4 个 key，
#   再跑 ssh "$HOST" 'bash /opt/kb/server-setup.sh' 续跑即可（脚本幂等）。
set -euo pipefail
: "${HOST:?用法: HOST=root@<ECS_IP> bash deploy/upload.sh}"
cd "$(dirname "$0")/.."

JAR=kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar
[ -f "$JAR" ] || { echo "!! 缺 $JAR（先在仓库根跑 mvn -pl kb-pipeline -am package）"; exit 1; }

echo "== 1/4 传应用与部署套件 =="
ssh "$HOST" 'mkdir -p /opt/kb'
scp "$JAR" "$HOST":/opt/kb/kb-pipeline.jar
scp deploy/docker-compose.yml deploy/kb-app.service deploy/start.sh \
    deploy/app.env.example deploy/server-setup.sh "$HOST":/opt/kb/

echo "== 2/4 导出并传 minio 镜像（164MB，gzip 后约 60MB，耐心等）=="
docker save minio:RELEASE.2025-07-23T15-54-02Z-local | gzip > /tmp/minio-local.tar.gz
scp /tmp/minio-local.tar.gz "$HOST":/tmp/

echo "== 3/4 服务器引导（docker/JDK/swap 检查 → 镜像 → 容器 → systemd → 冒烟）=="
if ! ssh "$HOST" 'bash /opt/kb/server-setup.sh'; then
  echo "!! 引导未完成（最常见：app.env 未填 key）"
  echo "   下一步：ssh $HOST 编辑 /opt/kb/app.env 填 4 个 key，然后重跑："
  echo "   ssh $HOST 'bash /opt/kb/server-setup.sh'"
  exit 1
fi
echo "== 4/4 完成：跟日志 journalctl -u kb-app -f；浏览器开 http://<ECS_IP>:8080/ =="
