# kb-mcp —— kb 检索/RAG 的 MCP server（stdio）

把 kb-pipeline 的 `/api/search`（纯检索）与 `/api/ask`（本地 qwen RAG 问答）暴露为标准 MCP 工具，
供任意 MCP 客户端（Claude Code / 其他 harness）挂载。生成端 token 走客户端侧订阅，
kb 后端不接任何外部 LLM API。

kb-parent 聚合子模块（仓库根 `mvn verify` 连同主干一起构建），版本随仓库 0.0.1-SNAPSHOT。

## 构建

```bash
mvn verify -pl kb-mcp            # 35 测试 + JaCoCo 80% 行覆盖门槛
mvn package -DskipTests -pl kb-mcp   # kb-mcp/target/kb-mcp-0.0.1-SNAPSHOT.jar（fat，含 Jackson）
```

## 工具

| 工具 | 后端 | 用途 |
|------|------|------|
| `search_kb(query, top_k?)` | GET /api/search | 纯检索（向量召回+RRF 混合+相邻合并），返回原文块给 agent 自行综合 |
| `ask_kb(query, top_k?)` | GET /api/ask | kb 本地小模型生成 + sources 溯源，作对照/快速通道 |

## 挂载（Claude Code）

项目级 `.mcp.json`（或 `claude mcp add` 等价配置）：

```json
{
  "mcpServers": {
    "kb": {
      "command": "java",
      "args": ["-jar", "D:/projects/kb/kb-mcp/target/kb-mcp-0.0.1-SNAPSHOT.jar"],
      "env": { "KB_BASE_URL": "http://localhost:8080" }
    }
  }
}
```

`KB_BASE_URL` 缺省 `http://localhost:8080`；要求 kb-pipeline 已启动（Milvus/ollama 等依赖随主服务）。

## 协议实现面（手写 JSON-RPC 2.0 over stdio，未引 MCP SDK）

- `initialize`（版本协商：回显已知版本，未知回退 2025-03-26）/ `notifications/initialized`
- `tools/list` / `tools/call`（工具级失败 → `isError:true` 文本；未知工具 → -32602；未知方法 → -32601；坏帧 → -32700；batch 聚合）
- `notifications/exit`
- **stdout 纪律**：只走协议帧，一切日志/异常走 stderr

## 扩展点

第 3+ 个工具出现时：在 `KbToolSpecs` 追加一个 `ToolSpec` 即可；声明面（name/description/schema）
已与执行面分离，届时可外置为 JSON 配置。
