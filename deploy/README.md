# kb ECS 部署手册（v0.1.0 · 2026-12-31）

目标：2c2g ECS 单机跑 kb-pipeline。Milvus 走 Zilliz 云，生成/嵌入/精排/VL 全在线
（硅基流动 + 智谱免费档），本地只跑 MySQL + MinIO + JVM。

## 内存预算（2G 实测口径）

| 组件 | 占用 | 说明 |
|---|---|---|
| MySQL | ~300MB | buffer pool 64M + perf schema off（compose 已调优，数据量 ~3MB） |
| MinIO | ~280MB | 缺省 |
| JVM | ~600MB | -Xmx512m（本机实测稳态堆用 132M，512 上限裕量充足） |
| **合计** | **~1.2G** | 余 ~800MB；建议另配 2G swap 兜底大文档峰值 |

## 服务器目录约定

```
/opt/kb/
  kb-pipeline.jar      # 应用（固定名，升级=覆盖+restart）
  app.env              # 密钥与环境（chmod 600，不进 git）
  docker-compose.yml   # mysql + minio
  kb-app.service       # systemd 单元
  start.sh             # 无 systemd 兜底
```

## 一键部署（推荐）

```bash
# 开发机 Git Bash（前提：ECS 已开 SSH 且密钥/密码可登）
HOST=root@<ECS_IP> bash deploy/upload.sh
# 停在「app.env 缺 key」时：ssh $HOST 填 /opt/kb/app.env 的 4 个 key，然后续跑：
ssh root@<ECS_IP> 'bash /opt/kb/server-setup.sh'
```

upload.sh 做四件事：传 jar+套件 → docker save 传 minio 镜像 → 服务器跑 server-setup.sh（装 docker 检 JDK/swap → 镜像 → 容器等 healthy → systemd 起应用 → curl 冒烟）→ 报完成。全幂等，反复跑安全。

另一条路：阿里云 Workbench CLI（免公网 IP/SSH 端口）——先 `workbench config` 配好凭证，之后上传与远程执行可托管给 Claude。以下分步手册两种路线通用。

## 部署步骤

### 0. 服务器装依赖（ECS，以 root 为例）

```bash
# Docker（Ubuntu 系；Alibaba Cloud Linux 把 apt 换 yum/dnf）
apt-get update && apt-get install -y docker.io docker-compose-v2 && systemctl enable --now docker
# 国内拉不动 docker hub 时配镜像加速：/etc/docker/daemon.json 加 registry-mirrors 后 restart docker

# JDK 21（Adoptium temurin，官方 API 拿版本+sha256 再下载对拍，不用 latest）
curl -s 'https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk' \
  | grep -o '"link":"[^"]*linux_x64[^"]*\.tar\.gz"' | head -1   # 取 link + 对应 checksum 下载解压
java -version   # 确认 21.x

# 2G swap（一次性）
fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo '/swapfile none swap sw 0 0' >> /etc/fstab
```

### 1. 开发机传文件（Windows，OpenSSH 自带 scp）

```bash
cd /d/projects/kb
ssh root@<ECS_IP> 'mkdir -p /opt/kb'
scp kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar root@<ECS_IP>:/opt/kb/kb-pipeline.jar
scp deploy/docker-compose.yml deploy/kb-app.service deploy/start.sh deploy/app.env.example root@<ECS_IP>:/opt/kb/
```

### 2. MinIO 镜像（本地构建版 registry 拉不到，二选一）

```bash
# 路线 A（确定性）：开发机导出 → 上传 → 导入
docker save minio:RELEASE.2025-07-23T15-54-02Z-local | gzip > /tmp/minio-local.tar.gz
scp /tmp/minio-local.tar.gz root@<ECS_IP>:/tmp/
# 服务器上：
ssh root@<ECS_IP> 'gunzip -c /tmp/minio-local.tar.gz | docker load'

# 路线 B（先试）：服务器直接拉官方 quay
docker pull quay.io/minio/minio:RELEASE.2025-07-23T15-54-02Z && \
  docker tag quay.io/minio/minio:RELEASE.2025-07-23T15-54-02Z minio:RELEASE.2025-07-23T15-54-02Z-local
```

MySQL 镜像：`docker pull mysql:8.4`（拉不动走 daocloud：`docker.m.daocloud.io/library/mysql:8.4` 后 retag）。

### 3. 起容器（服务器）

```bash
cd /opt/kb && docker compose up -d
docker compose ps    # 等 mysql/minio 都 healthy（mysql 首次初始化 ~30s）
```

桶 kb-uploads 应用启动时自动创建；MySQL 表结构由 schema.sql 幂等初始化——都不用手动建。

### 4. 配环境（服务器）

```bash
cd /opt/kb
cp app.env.example app.env
vim app.env    # 填 4 个 key：SILICONFLOW_API_KEY / SILICONFLOW_RERANK_KEY / ZHIPU_API_KEY / MILVUS_TOKEN
chmod 600 app.env
```

> ⚠️ **硅基流动 key 有有效期**——部署前确认是新 key（开发机 `secrets/siliconflow-key.txt` 同步更新）。

### 5. 起应用（systemd）

```bash
cp /opt/kb/kb-app.service /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now kb-app
journalctl -u kb-app -f    # 看到 "Started KbApplication in ~8 seconds" 即就绪
```

## 冒烟验证清单

```bash
# 1. 检索探活（返回 JSON 数组 = MySQL+Milvus+rerank 全链路通）
curl 'http://localhost:8080/api/search?q=rag'

# 2. 上传一个 docx → 全链路入库（在线 VL 约 1-2 分钟）
curl -F "files=@/tmp/test.docx" http://localhost:8080/api/files
journalctl -u kb-app -f    # 依次出现：拆分完成 → 认领 N 张 → 本轮完成 → 切块入库完成

# 3. 终态确认（status=READY, done=total）
mysql -h127.0.0.1 -P3307 -ukb -pkb-mysql-2026 kb -e "select file_id,status,total_images,done_images from kb_document order by updated_at desc limit 3"

# 4. Web 界面：http://<ECS_IP>:8080/（问答 + 文档管理）
```

## 安全

- 安全组只放行 8080（不需要公网访问就改走 SSH 隧道：`ssh -L 8080:127.0.0.1:8080`）；**3307/9002/9003 绝不公网放行**（compose 已绑 127.0.0.1）
- app.env 含全部密钥：`chmod 600`，永不进 git
- MinIO 控制台走隧道访问：`ssh -L 9003:127.0.0.1:9003 root@<ECS_IP>` → http://localhost:9003

## 已知边界

- **大 docx 必炸**：POI DOM 膨胀 5-10 倍，2G 机实际安全上传上限 ~50MB（yml multipart 500MB 是上限不是承诺）；285MB 级需等 SAX 流式重写
- 智谱 VL 免费档白天偶发 429：链路内置 60s 重派自愈，批量入库期间属正常
- 免费池三模型都是免费档：单模型 429 时 PooledChatModel 自动 failover

## 运维速查

```bash
journalctl -u kb-app -f                 # 跟日志
systemctl restart kb-app                # 重启
# 升级：scp 新 jar 覆盖 /opt/kb/kb-pipeline.jar（先 cp 备份）→ restart
# 回滚：mv 备份回来 → restart
docker compose ps && free -h            # 容器与内存水位
```
