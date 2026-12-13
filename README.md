# kb-pipeline：200万字云文档 → 本地知识库

## 目录结构

```
D:\projects\kb\
├── pom.xml                  # Java 21 + LangChain4j 1.0.0(核心) / 1.0.0-beta5(社区模块)
├── src\main\java\com\kb\
│   ├── Main.java            # 入口：parse / chunk / ingest / ask 四个子命令
│   ├── model\               # DocNode / Chunk（chunks.jsonl 是唯一数据源头）
│   └── cli\                 # 四个子命令实现
├── data\                    # 数据目录
│   ├── source.docx          # 原始文档（WPS导出，285MB）
│   ├── doc.json             # parse 产物：43,283 节点
│   ├── images\              # 抽出的 1,698 张图
│   ├── ocr_results.jsonl    # PaddleOCR 结果（1,325 张文字图）
│   ├── vl_results.jsonl     # qwen2.5vl 视觉描述（373 张图表）
│   └── chunks.jsonl         # 分块产物：3,327 块（唯一数据源头，永久保存）
├── milvus\                  # 基础设施（compose：etcd + milvus + attu）
│   ├── docker-compose.yml
│   └── volumes\             # Milvus 持久化数据（kb_chunks collection 在此）
├── tools\                   # 辅助脚本（入 git；要长期留用的脚本放这里，别用 tmp_ 前缀）
│   ├── Get-VerifiedDownload.ps1   # 下载校验闸门（见下方"下载三步走纪律"）
│   ├── ocr_batch.py / vl_batch.py # 图片批处理，全流程第 2 步
│   ├── make_browse.py             # 由 chunks.jsonl 生成 data\browse.html
│   └── peek.py / ocr_stats.py / chunk_check.py / schema.py   # Milvus / OCR / 切块结果检查
└── tmp_*.py / tmp_*.log / tmp_*.txt   # 临时文件：可删；被 .gitignore 排除，删了 git 找不回
```

## 环境

| 组件 | 位置/命令 |
|---|---|
| JDK 21 | `D:\soft\jdk21\jdk-21.0.13+9`（JAVA_HOME 已设用户级） |
| Maven | `D:\soft\apache-maven-3.6.3` |
| Milvus 2.5.18 | `cd D:\projects\kb\milvus && docker compose up -d`（19530，无认证，本地存储模式） |
| 可视化 | Milvus 内置 WebUI http://127.0.0.1:9091/webui/（attu 暂缓，见坑13） |
| Web 上传服务 | `java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar web` → http://127.0.0.1:8080（上传到 minio kb-uploads 桶，见坑15） |
| minio 对象存储 | http://127.0.0.1:9001 控制台（minioadmin/minioadmin），API :9000 |
| Ollama | bge-m3(embedding,1024维) / qwen2.5:7b(对话) / qwen2.5vl:7b(视觉) |
| PaddleOCR | Python 3.11.9 (pyenv)，mobile 模型 |

## 全流程命令

```powershell
# 1. 解析 docx → doc.json + images/
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar parse D:/projects/kb/data/source.docx

# 2. 图片批处理（OCR → 稀疏的走VL）
python tools/ocr_batch.py && python tools/vl_batch.py

# 3. 分块 → chunks.jsonl（唯一数据源头）
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar chunk D:/projects/kb/data/doc.json

# 4. 入库（幂等：先删collection全量重灌；超长块自动切1200字）
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar ingest D:/projects/kb/data/chunks.jsonl

# 5. RAG 问答
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar ask "你的问题"

# 6. Web 文件上传服务（minio 桶 kb-uploads，Ctrl+C 退出）
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar web
```

## 当天踩坑记录（按时间序）

1. **GitHub 直连被重置** → ghfast.top 镜像代理下载 release 文件
2. **wsl --install 在线安装卡死 25 分钟** → 改下 MSI 直装（注意：下载被截断会出现 1619/1620 错误，验证文件头 D0 CF 11 E0）
3. **Docker Desktop 启动失败** → VirtualMachinePlatform Windows 功能未启用，dism 启用+重启
4. **minio 镜像全镜像源 403** → minio 改 AGPL 后被加速站白名单排除；改用 Milvus 本地存储（COMMON_STORAGE_TYPE=local）彻底去掉 minio
5. **langchain4j 版本**：核心 1.0.0 + 社区模块(ollama/milvus) 必须用 1.0.0-beta5，groupId 相同版本号不同
6. **POI 拒绝打开** → ZipSecureFile.setMaxFileCount(20000)（1692 zip 条目 > 默认 1000 防炸弹上限）
7. **OCR 慢** → 默认 server 模型 CPU 单张 30s；换 PP-OCRv5_mobile_det/rec 提速 15 倍
8. **Ollama bge-m3 上下文** → 默认 ctx 2048 token，超长块报 "input length exceeds"；ingest 里切 1200 字子段
9. **fat jar 里 gRPC 死活连不上（DEADLINE_EXCEEDED）但普通 classpath 正常** → Maven Shade 必须加 ServicesResourceTransformer 合并 META-INF/services，否则 gRPC/netty SPI 注册文件被覆盖
10. **localhost 在容器/Java 里的坑** → Attu 填 milvus-standalone:19530（容器名）；Java 连 127.0.0.1
11. **wslrelay.exe 抢占 127.0.0.1:19530**（WSL 端口镜像）→ 实测不影响实际连接，但排查时容易误导
12. **PowerShell 传参** → -Dfile.encoding 要加引号；python -c 一律改写临时脚本文件
13. **milvusdb/milvus 官方源拉不到新版本**（2.4 系之外）→ daocloud 镜像站显式拉取 v2.5.18 + 本地 retag，compose 仍 pin v2.5.18；本地 digest `sha256:36c29080...`（Docker Hub 直连不通，官方 digest 对拍未完成，网络可用时补验）。升级 2.4→2.5 后用内置 WebUI 替代 attu（attu v3.0 仅支持 2.6+）
14. **minio 镜像国内全 registry 通道不分发**（AGPL 白名单排除：官方源 denied、daocloud invalid repository、1ms/1panel not found/超时）→ 走 dl.minio.org.cn 官网下二进制（版本 RELEASE.2025-07-23T15-54-02Z，org.cn 比官方滞后约 3 个月属正常）+ sha256 对拍官方 checksum + alpine 基底本地构建 `minio:RELEASE...-local`（构建目录 milvus/minio-build/，106MB 二进制已 gitignore）。Docker Hub API / quay API / GitHub release asset 三渠道当时均不可达，可日后重试直连
15. **shade fat jar 焊死 spring.factories（CLI 无症状的深坑，Web 模式全面爆发）** → AppendingTransformer 是裸字节拼接，某依赖的 spring.factories 末行无换行，把 Boot 主 jar 的键行焊死 → ConfigDataEnvironmentPostProcessor 等十几个 listener/后处理器解析丢失 → **application.yml 永不加载**（minio 配置 null、lazy 失效、multipart 限制失效全同因）。文本 grep 看着正常但 Properties 解析全丢。诊断套路：jshell 探针 `SpringFactoriesLoader.loadFactories(ApplicationListener.class)` 计数，只剩 1 个即中招。修复：**弃 shade 切 spring-boot-maven-plugin repackage**（嵌套 jar 结构无需合并任何注册文件），运行命令 java -cp 改 java -jar。连带发现：yml 的 `spring.main.web-application-type: none` 会覆盖代码里 builder.web(SERVLET)——web/CLI 模式统一由 Main 按子命令裁决，yml 不再配置

## 纪律（阶段2定下的架构原则）

- **chunks.jsonl 是唯一数据源头**，向量库只是衍生物，随时可全量重灌；
- embedding 锁定 bge-m3（1024维）；换模型=重算全库，从 chunks.jsonl 重跑 ingest 即可；
- ingest 幂等（删库重灌），检索代码只走 LangChain4j EmbeddingStore 抽象；
- 图片文本合并策略：OCR(chars≥50) 优先，稀疏图走 VL 描述，两者并入 chunk 正文。

## 下载三步走纪律（供应链安全，2026-11-20 立）

教训：镜像加速站是不可信的第三方再分发；attu:latest 不 pin 版本导致 v3.0 不兼容事故。

1. **查官方**：先 api.github.com / vendor API 拿「准确版本号 + sha256/digest」（信任锚，永远直连官方）；
2. **走通道**：官方直连优先，不通才走镜像/代理——镜像只当传输管道，不当信任源；
3. **验哈希**：`tools/Get-VerifiedDownload.ps1 -Url <下载> -Sha256 <官方哈希> -Out <落盘>`，不匹配自动删并报警；
4. **pin 死版本**：任何安装/镜像不用 latest，写全版本号；
5. 无官方哈希的下载不安装，换渠道。

已按此补验（均通过）：JDK 21.0.13+9（a4dbaa05...）、WSL 3.0.5 MSI（2313efc5...）。

## 待做（阶段3，练手主战场）

- [ ] 查询改写 agent（多子查询召回）
- [ ] 自检 agent（依据不足自动重检索）
- [ ] 混合检索+重排（BM25+向量+RRF+rerank）
- [ ] @Tool 工具化（查库/定位原文/展示图片）
- [ ] 评测集 30~50 题回归
