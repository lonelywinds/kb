# kb —— 企业级 RAG 知识库问答系统

> 200 万字多模态中文语料 → 混合检索 → 溯源问答。Java 21 + Spring Boot 3 + LangChain4j 全链路自建，
> 从 docx 解析、图片 OCR/视觉描述，到向量+BM25 混合召回、两阶段查询改写、拒答门，再到手写 MCP server。
> 工程踩坑与决策记录见 [docs/工程日志.md](docs/工程日志.md)。

![前端问答页](kb-frontend-home.png)

## 架构

```
docx(285MB) ──parse──> doc.json(43,283节点) + 1,698张图
                          │
              PaddleOCR(1,325张文字图) + qwen2.5vl(373张图表描述)
                          │
                       chunk ──> chunks.jsonl(3,327块, 唯一数据源头)
                          │  Kafka 异步摄取 + 文档版本化 + 幂等重灌
                          ▼
                    Milvus 2.5 (bge-m3, 1024维)          MySQL(元数据)  MinIO(原始文件)
                          │
   用户查询 → QueryRewriter(两阶段改写,组间RRF)
           → 向量召回 + BM25 召回 → HybridRanker(RRF融合+相邻块合并)
           → Rerank(TEI交叉编码器) → RefusalGate(拒答门)
           → LLM(本地qwen / 在线GLM-4-9B 路由) → 流式答案 + 引用溯源
                          │
            AnswerCacheService(答案缓存)   AutoIngestWatcher(自动摄取)
                          │
              kb-mcp: 手写 JSON-RPC 2.0 over stdio, 把检索/问答暴露为 MCP 工具
```

## 四个核心亮点

### 1. 混合检索 + 两阶段查询改写
- 向量召回（bge-m3）+ BM25 关键词召回双路并行，**RRF 融合**（只看排名，避开分数归一化难题）+ 相邻块合并恢复上下文；
- 查询先经两阶段改写：利用库内主题反馈改写原始问题，再对各改写分组独立召回、组间 RRF 融合——口语化、指代型问题也能命中；
- rerank 用 TEI 交叉编码器精排，收益边界有实验数据支撑（`tools/rerank-compare-tei.json`）。

### 2. 检索置信度拒答门（防幻觉）
- 语料里没有的问题**明确拒答**而不是硬编：RefusalGate 基于检索置信度判定，评测集 absent 层 5/5 全部正确拒答；
- 每个答案带引用溯源（来源 chunk + 章节路径），可回查原文。

### 3. 手写 MCP server（不用 SDK）
- [kb-mcp](kb-mcp/README.md)：JSON-RPC 2.0 over stdio 协议面全部手写——initialize 版本协商、tools/list、tools/call、batch 聚合、错误码（-32602/-32601/-32700）；
- **stdout 只走协议帧，日志/异常全走 stderr** 的纪律；35 个测试 + JaCoCo 80% 行覆盖门槛；
- 任何 MCP 客户端（Claude Code 等）可挂载，把知识库变成 Agent 的工具。

### 4. 200 万字真实多模态语料
- 不是 demo 语料：285MB 真实 docx → 43,283 结构节点 → 1,698 张图片，其中 1,325 张走 PaddleOCR、373 张走 qwen2.5vl 视觉描述，文本并入对应 chunk 正文——图表内容同样可检索；
- 完整摄入管线：Tika/POI 解析、语义切块、Kafka 异步摄取、文档版本化与跨版本幂等（chunk id 加文档盐防主键相撞）、MinIO 原始文件存档、答案缓存、目录自动摄取调度。

## 评测（自建 70 题标注集，六层分层）

检索质量随版本演进（各层 n：guard=8 / direct=22 / rewrite=22 / hard=10 / cross=3 / absent=5）：

| 版本 | direct R@5 / MRR | hard R@5 / R@20 | rewrite R@5 | guard R@5 | cross | absent 正确拒答 |
|---|---|---|---|---|---|---|
| v1 混合检索初版（2026-12-13） | 1.000 / 0.830 | 0.50 / 0.70 | 0.909 | 0.750 | 1.000 | 5/5 |
| v2 调参（2026-12-29） | 0.955 / 0.909 | 0.80 / 0.90 | 0.909 | 0.500 | 1.000 | 5/5 |
| **v3 两阶段改写（当前）** | **1.000 / 0.932** | **0.90 / 1.00** | 0.864 | 0.750 | 1.000 | **5/5** |

- 分层含义：direct=原文直问；rewrite=口语化改述；hard=相邻块/同章干扰；cross=跨章节；guard=全局概况；absent=库内不存在（考拒答）；
- 明细与复跑脚本：`tools/retrieval_eval.py` + `tools/retrieval-baseline-*.json`；
- 结论：两阶段改写把最难的两层（hard/cross）推到 0.9~1.0，且**零幻觉代价**（absent 层从初版起保持全拒答）。

## 框架选型记录

- **LangChain4j（核心 1.0.0 + 社区模块 1.0.0-beta5）而非 Spring AI**：选型时 LangChain4j 对 Milvus/Ollama 的社区模块先成熟。使用姿势是「**胶水用框架，核心自己写**」：模型接入和 EmbeddingStore 抽象用框架（换向量库只改一个实现类），混合检索融合、查询改写、拒答门这些效果核心全部自己写——可测、可调、可讲。已知代价：核心与社区模块版本号分裂（坑 5，见工程日志）。
- **MCP 不用官方 SDK**：协议本身只有十几个方法，依赖树重；手写换来错误码、帧解析、batch 聚合的精确控制与测试覆盖。
- **生成端路由**：本地 qwen 与在线 GLM-4-9B 双通道，`LlmRoutingConfig` 统一切换——演示环境无 GPU 也能跑。
- **存储跟着数据量走**：本地实验环境 Milvus（吞吐/重灌快），3 千块量级的演示部署计划换 sqlite-vec（见路线图）。

## 快速启动

依赖：JDK 21、Maven、Docker（含 compose）、Ollama（bge-m3 / qwen2.5:7b / qwen2.5vl:7b）。

```powershell
# 1. 基础设施（Milvus + Kafka + MySQL + MinIO）
cd milvus && docker compose up -d && cd ..
# （kafka/、mysql/、minio/ 目录各有 compose，按需启动）

# 2. 构建与测试（聚合构建，kb-mcp 含 35 测试 + 80% 覆盖率门槛）
mvn verify

# 3. 启动 Web 服务（上传/检索/问答 API + 内置前端）
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar web   # http://127.0.0.1:8080

# 4. 数据摄入（幂等，可重复执行）
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar parse D:/projects/kb/data/source.docx
python tools/ocr_batch.py && python tools/vl_batch.py    # 图片 OCR / 视觉描述
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar chunk D:/projects/kb/data/doc.json
java -jar kb-pipeline/target/kb-pipeline-0.0.1-SNAPSHOT.jar ingest D:/projects/kb/data/chunks.jsonl

# 5. 评测回归
python tools/retrieval_eval.py
```

语料与中间产物（source.docx / chunks.jsonl 等）不入 git（体积原因），详见 [docs/工程日志.md](docs/工程日志.md)。

## 仓库结构

```
kb-pipeline/   摄入管线 + Web 服务 + RAG 链路（Spring Boot 3, Java 21）
kb-mcp/        手写 MCP server（JSON-RPC 2.0 over stdio）
tools/         评测/OCR/VL/检索检查脚本 + 评测基线 JSON
docs/          设计文档 + 工程日志（15 个踩坑实录）
milvus/ kafka/ mysql/ minio/ rerank/   基础设施 compose
```

## 路线图

- [ ] 演示部署瘦身版：sqlite-vec 替 Milvus + API 化 embedding/生成，目标 2C2G 单机可跑
- [ ] 自检 agent（依据不足自动重检索）
- [ ] @Tool 工具化（查库/定位原文/展示图片）
- [ ] 评测集扩到 100+ 题，hard/absent 层加权
