# Eureka MCP Gateway

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

把存量 Eureka / Spring Cloud REST 服务，零改动暴露为受治理的 MCP 工具。

> **Eureka-native MCP bridge for legacy Spring Cloud REST services.**

本项目是一个开源参考实现，聚焦一个很窄的场景：**已有 Eureka 注册中心、已有 Spring Cloud REST 服务、需要把这些接口有控制地暴露给 AI Agent**。不做 Nacos 兼容，不做通用 API 网关，也不对标 Higress / Kong 的全功能数据面。

> 范围：**只支持 Eureka**（存量 Spring Cloud 服务），不兼容 Nacos。
> 状态：**PoC / 参考实现**，适合评估、二次开发和内部试点，不建议未经加固直接上生产。

> **实测状态（2026-12-09）**：PoC 已在 Docker 中跑通。Eureka 发现 → MCP 工具发现 → 请求转发到后端 → 调用级 ACL → API Key 认证 → 审计 → 结构化错误自愈，全部验证通过。
> 新增三项能力也已完成实测：**OpenAPI 自动生成 MCP 工具**、**tools/list 按 Agent 权限过滤**、**OpenAPI 变更检测与分级告警**。

## 它解决什么

存量 Spring Cloud 服务的 REST API，要给用户 Agent 用，直接暴露有三个问题：
1. Agent 不懂 REST，需要 MCP 工具语义
2. 不能让 Agent 无限制调用所有接口（写操作、敏感接口）
3. 后端参数一变，Agent 就报错

本网关在同一层解决：
- **协议转换**：REST → MCP 工具（Streamable HTTP / Stateless）
- **自动建模**：从 Eureka 实例抓取 OpenAPI，自动生成附加 MCP 工具定义
- **受控暴露**：API Key 认证 + tools/list 过滤 + 调用级 ACL + 只读约束
- **演进场**：Agent 看到的工具 schema 稳定，后端参数映射在配置层，改名不扰 Agent
- **变更检测**：OpenAPI 快照对比，新增参数 / 删除参数 / 必填变化 / 类型变化分级记录
- **可审计**：每次调用结构化审计（脱敏）

## 架构

```
Agent ──MCP/HTTP──> [mcp-gateway] ──REST──> [demo-service] (Eureka 注册)
                          │
                          ├── 轮询 /eureka/apps 发现实例
                          ├── 拉取 /v3/api-docs → 自动生成工具目录
                          ├── OpenAPI 快照对比 → 分级变更日志
                          ├── API Key + tools/list 过滤 + 调用级 ACL
                          ├── 参数映射（门面层）
                          └── 审计日志
```

设计背景与方案取舍见 [`docs/design.md`](docs/design.md)。

## 快速开始

前置：Docker + Docker Compose（本机无需 Java/Maven）。

```bash
# 一键启动（首次会拉取 Maven 镜像并编译，约几分钟）
docker compose up -d --build

# 查看状态
docker compose ps

# 验证 Eureka 注册
curl http://localhost:8761/eureka/apps

# 验证 demo-service OAS
curl http://localhost:18081/v3/api-docs

# 验证网关 MCP 端点（需在容器网络内；宿主端口映射在 Docker Desktop 上可能不生效）
docker run --rm --network eureka-mcp-gateway_emg-net docker.1ms.run/library/alpine:3.20 \
  wget -qO- --header="X-API-Key: demo-analyst-key" http://emg-gateway:8080/mcp
```

## 接入 Agent

MCP 端点：`http://localhost:8080/mcp`，Header 带 `X-API-Key`。

```json
{
  "mcpServers": {
    "eureka-gateway": {
      "url": "http://localhost:8080/mcp",
      "headers": { "X-API-Key": "demo-analyst-key" }
    }
  }
}
```

内置三个测试 Agent（见 `mcp-gateway/src/main/resources/application.yml`）：

| Agent | API Key | `tools/list` 可见工具 |
|---|---|---|
| internal-analyst | `demo-analyst-key` | 2 个静态工具 + `demo_service_count_orders` |
| readonly-bot | `demo-bot-key` | 仅 `get_order` |
| admin | `demo-admin-key` | 全部 |

> 上述 API Key 都是**本地演示默认值**，由 `EMG_ANALYST_API_KEY` / `EMG_BOT_API_KEY` / `EMG_ADMIN_API_KEY` 环境变量提供覆盖。请勿把演示密钥用于生产环境，详见 [SECURITY.md](SECURITY.md)。

### OAS 自动生成与变更检测

`application.yml` 中显式声明要抓取的服务和路径，避免误把写接口直接开放给 Agent：

```yaml
gateway:
  openapi:
    enabled: true
    refresh-interval-ms: 15000
    expose:
      - service-id: DEMO-SERVICE
        path-patterns:
          - /api/orders/count
```

当前只转换 **GET** 操作，生成的工具名如：

```text
demo_service_count_orders
```

观察端点（需 API Key）：

```bash
# 所有工具（含来源：configured / openapi-generated）
docker run --rm --network eureka-mcp-gateway_emg-net docker.1ms.run/library/alpine:3.20 \
  wget -qO- --header="X-API-Key: demo-admin-key" http://emg-gateway:8080/gateway/tools

# OpenAPI 变更记录
docker run --rm --network eureka-mcp-gateway_emg-net docker.1ms.run/library/alpine:3.20 \
  wget -qO- --header="X-API-Key: demo-admin-key" http://emg-gateway:8080/gateway/tool-changes
```

变更分级：

- `INFO`：`TOOL_ADDED`、`OPTIONAL_PARAM_ADDED`、`REQUIRED_FLAG_RELAXED`
- `BREAKING`：`TOOL_REMOVED`、`PARAM_REMOVED`、`REQUIRED_PARAM_ADDED`、`REQUIRED_FLAG_CHANGED`、`TYPE_CHANGED`

## 验收用例

| # | 用例 | 预期 | 实测 |
|---|---|---|---|
| 1 | MCP Inspector 连接，列出工具 | 看到静态工具 | ✅ |
| 2 | 调用 `get_order(orderId=ORD-1001)` | 返回订单 JSON | ✅ 经 Eureka 转发到后端 |
| 3 | 用 `demo-bot-key` **调用** list_orders | 被 ACL 拒绝，`isError:true` | ✅ 调用级 ACL 生效 |
| 4 | 用错误 API Key 调用 | 401 + JSON-RPC 错误 | ✅ |
| 5 | 缺必填参数 | `isError:true` + 明确提示（LLM 自愈） | ✅ |
| 6 | 审计日志 | 每次调用有 `AUDIT` 记录 | ✅ 含 agent/tool/target/status |
| 7 | `demo-bot-key` 执行 `tools/list` | 只返回 `get_order` | ✅ tools/list 已按 Agent 过滤 |
| 8 | `demo-analyst-key` 执行 `tools/list` | 返回 2 个静态工具 + `demo_service_count_orders` | ✅ |
| 9 | OAS 自动生成工具 | `demo_service_count_orders` 出现在 `/gateway/tools` | ✅ |
| 10 | 调用 OAS 生成工具 | 返回 `{"statusFilter":"SHIPPED","count":1}` | ✅ 真实转发到后端 |
| 11 | 把示例接口 `status` 从可选改为必填 | 产生 `BREAKING / REQUIRED_FLAG_CHANGED` | ✅ 恢复后产生 `INFO / REQUIRED_FLAG_RELAXED` |
| 12 | demo-service 扩到 2 副本，反复调用 | 轮询到不同实例，不中断 | 待验证 |

### 已知限制（PoC 阶段）

- **当前实现是 HTTP/JSON-RPC 边界过滤器**：为避免改 Spring AI 1.1.8 SDK 内部实现，`tools/list` 过滤和动态工具注入在 `McpDynamicToolsFilter` 中完成。生产化时建议换成原生自定义 `McpStatelessSyncServer` handler 或按 Agent 角色拆分 MCP 端点。
- **变更检测目前是轮询 + 内存记录**：默认 15 秒抓取一次 OpenAPI；`/gateway/tool-changes` 只保留最近 100 条，重启后清空。生产环境应落到可持久化存储，并接 `notifications/tools/list_changed`。
- **自动生成只覆盖 GET**：写操作需要审批流、幂等键、二次确认之后才能暴露。
- **只生成“附加工具”**：`application.yml` 中手工定义的稳定工具优先，OAS 自动生成的工具不会覆盖它们。这样保证后端参数变化时可以先靠 `param-mapping` 兜住，不必立刻改 Agent schema。
- **契约变化不会自动改写稳定 schema**：新增可选参数会进入生成工具的 schema；破坏性变化只记录告警，不绕过审批直接改 Agent 看到的稳定契约。

## 踩坑记录（2026-12-09 实测）

- **MCP Server 工具注解是 `org.springaicommunity.mcp.annotation.McpTool` / `McpToolParam`**（来自 `org.springaicommunity:mcp-annotations`，由 starter 传递依赖）——不是 `org.springframework.ai.tool.annotation.Tool`。两者都存在且都能生成工具，但只有 `@McpTool` 会被 MCP Server 的注解扫描器（`McpServerAnnotationScannerAutoConfiguration`）直接注册。用 `@Tool` 时 `tools/list` 会空（日志 `No tool methods found`），除非额外注册 `ToolCallbackProvider` bean。中文文档说 `@McpTool` 是对的，只是没写全包名。**以 jar 内容为准**。
- **Spring AI 2.0.x 依赖 Spring Boot 4.x（Jackson 3），不能配 Boot 3.5**。运行时报 `NoClassDefFoundError: com/fasterxml/jackson/annotation/JsonSerializeAs`。本项目锁定 **Spring AI 1.1.8 + Boot 3.5.6**（1.1.8 依赖 Boot 3.5.15，Jackson 2 兼容）。升级前务必核对 starter 的 pom 里 `spring-boot-starter-web` 版本。
- **`@Tool` 方法默认不会被 MCP Server 注册**（`tools/list` 返回空，日志 `No tool methods found`）。1.1.8 的 MCP 注解扫描器只认 MCP 专用注解。解法：显式提供一个 `ToolCallbackProvider` bean（`MethodToolCallbackProvider.builder().toolObjects(tools).build()`），由 `ToolCallbackConverterAutoConfiguration` 转成 MCP 工具。见 `McpToolConfig.java`。
- **`spring-boot-maven-plugin` 不能放在父 pom 的 `<plugins>`**，父工程 `pom` 打包执行 repackage 会失败。放 `<pluginManagement>`，子模块显式声明。
- **Docker 直连 Docker Hub 超时**：用 `docker.1ms.run/library/xxx` 完整路径拉取，不用重启 daemon（本机有 19 个运行容器，重启会打断 Dify/aiflow）。

## 关键设计：后端参数改名，Agent 零改动

场景：后端把 `orderId` 改名为 `order_no`。

- **改之前**：`backend.param-mapping: { orderId: orderId }`
- **改之后**：`backend.param-mapping: { orderId: order_no }`
- Agent 看到的工具 schema（`get_order` 的参数 `orderId`）和 MCP 方法签名 **一行不改**。

这就是"稳定门面层"：契约与实现解耦。

## 目录结构

```
eureka-mcp-gateway/
├── LICENSE                   # Apache-2.0
├── NOTICE
├── CONTRIBUTING.md
├── SECURITY.md
├── docs/design.md            # 设计背景与方案取舍
├── pom.xml                  # 父工程，统一版本
├── Dockerfile               # 多阶段构建（--build-arg APP=xxx）
├── docker-compose.yml       # 一键编排
├── eureka-server/           # 注册中心
├── demo-service/            # 模拟存量服务（springdoc + Eureka）
└── mcp-gateway/             # 核心网关
    └── src/main/java/io/github/eurekamcp/gateway/
        ├── config/          # 配置模型（工具/ACL/OpenAPI 抓取范围）
        ├── discovery/       # Eureka 适配层（轮询 + 多实例轮询）
        ├── security/        # API Key 认证 + 身份上下文
        ├── audit/           # 审计日志
        └── tool/            # MCP 工具定义 + 执行器 + OAS 目录 + 变更检测
            ├── OpenApiToolCatalog.java     # OAS 抓取、转换、快照对比
            ├── McpDynamicToolsFilter.java  # tools/list 过滤 + 动态工具调用
            └── GatewayAdminController.java # 运维观察端点
```

## 下一步（PoC 验证后）

1. 把 HTTP 边界过滤器替换为原生 MCP Server handler，减少协议边界 hack
2. 变更记录持久化，并接 `notifications/tools/list_changed`
3. base + overlay 配置合成，工具描述可人工微调
4. 写操作工具集 + 审批流
5. 审计落地到不可篡改存储

## 贡献

欢迎 Issue 和 PR。贡献前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。

本项目刻意保持小而专：优先合并与 **Eureka 发现、REST→MCP 映射、Agent 治理、契约变更稳定性** 直接相关的改动；通用 MCP 网关能力、多注册中心兼容、复杂管理 UI 暂不在范围内。

## 安全

演示密钥、威胁模型与生产加固建议见 [SECURITY.md](SECURITY.md)。
如果发现安全问题，请不要公开 Issue，按 [SECURITY.md](SECURITY.md) 中的方式私下报告。

## 许可

[Apache License 2.0](LICENSE)。

Copyright 2026 Eureka MCP Gateway contributors.
