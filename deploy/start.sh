#!/usr/bin/env sh
# 兜底启动（无 systemd 场景）：nohup sh start.sh & ；日志落同目录 app.log
# 常规部署用 systemd（kb-app.service），本脚本只是保险。
cd "$(dirname "$0")" || exit 1
set -a
. ./app.env
set +a
exec java $JAVA_OPTS -jar kb-pipeline.jar > app.log 2>&1
