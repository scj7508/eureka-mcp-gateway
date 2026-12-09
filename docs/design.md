# 面向 Eureka 的 MCP 网关 — 可行性分析与设计方案

> 调研日期：2026-12-09
> 背景：存量 Spring Cloud / Eureka 微服务，需要有控制地暴露给 AI Agent。
> 问题：能否参考 Higress 自研一个面向 Eureka 的 MCP 网关？

---

## 一、结论

**可以做，但不要照搬 Higress 整个网关。**

Higress 值得借鉴的是四层组合逻辑，而不是 Envoy + Istio + Wasm 数据面：

1. **服务发现适配层** — 从注册中心拿实例和元数据（Eureka 场景下替换为 `/eureka/apps` 轮询）
2. **转换层** — OpenAPI 3.0 → MCP YAML（工具定义 + 请求/响应模板）
3. **MCP 协议层** — Streamable HTTP 优先；SSE 才需要 Redis pub/sub 做会话保持
4. **治理层** — 下游认证（Agent→网关）、上游凭证隔离（网关→后端）、工具级 ACL、限流、审计

其中第 2 层有可直接复用的开源 CLI，第 1、3 层有大量成熟 SDK。第 4 层治理能力在市面产品上已成熟（见 2.1 节）——**因此本方案的价值不在于重写网关，而在于补上产品普遍缺失的"参数演进不打扰 Agent"能力（第 5 节）和 Eureka 深度适配**。是否自研应基于这个差异化点判断，而非"没有现成产品"。

**关于"做开源产品对标 Higress"**：技术上可行，但定位要改——通用 MCP 网关赛道已拥挤（agentgateway 约 6.3k star、Unla 约 2.3k、Bifrost 约 9.8k，详见 2.4 节）。唯一站得住脚的定位是**注册中心原生的 MCP 网关**（Eureka 一等公民 + 参数演进免打扰），而不是做一个全功能网关去对标 Higress。

**范围已收窄（2026-12-09）**：本项目定位为**面向 Eureka 的开源参考实现**，且**只支持 Eureka、只服务存量 Spring Cloud 服务**，不兼容 Nacos。因此 2.4 节中关于"Eureka 存量 + Nacos 增量双栈"的建议不再适用——那是针对"做通用开源产品"的叙事。当前目标收敛为：把存量 Eureka 服务受控暴露给 Agent，做透这一件事；代码按可开源标准组织（许可证、脱敏、文档），但不为通用性过度抽象。

---

## 二、现成轮子盘点（2026-12-09 核实）

| 项目 | 能用什么 | 关键数据 / 判断 |
|---|---|---|
| **Higress `openapi-to-mcp`** | Go CLI，把 OAS 3.0 转成 Higress 格式的 MCP YAML（含 `tools[].requestTemplate` / `responseTemplate`） | 独立开源，可直接作为转换层。`go install github.com/higress-group/openapi-to-mcpserver/cmd/openapi-to-mcp@latest` |
| **Higress MCP YAML 格式** | `server.name` + `tools[]`（name / description / args / requestTemplate / responseTemplate），配 Go Template + GJSON 做精细化请求响应处理 | 格式设计成熟，可直接借鉴为自研网关的工具schema |
| **`xiaozhug/ai-mcp-bridge`** | Java，REST Controller → MCP 工具，支持 Nacos / Eureka / Consul / Zookeeper 四注册中心，含 MCP Registry + 负载均衡 + 编译时元数据生成 | Apache-2.0，**12 stars / 3 forks**，最后推送 2026-01-23（约 10 个月未更新）。采用度低，适合读代码参考思路，不建议直接生产依赖 |
| **`swagger-gateway-mcp`** | npm 包，从 Spring Cloud Gateway / knife4j 自动发现微服务，或直读 OpenAPI/Swagger；支持 stdio + Streamable HTTP | 1.0.1（2026-06-05），周下载 11，单维护者。轻量 PoC 可参考，治理能力不足 |

**判断**：转换层和协议层都有成熟东西可借；Eureka 适配层需要自己写（现成方案采用度都低）；治理层必须自己写。

### 2.1 成熟产品现状（2026-12 核实）—— 对"要不要自研"的影响

这套方案的主体（REST→MCP + 工具级治理）**已经有成熟产品，成熟度高于自研**。分三档：

| 档位 | 产品 | REST→MCP | 工具级治理 | 协议版本 | 许可 / 支撑 |
|---|---|---|---|---|---|
| **一档：生产可用** | **Higress** | Wasm 插件 YAML + `openapi-to-mcp`；Nacos 联动 | 工具级 ACL、`Mcp-Name` Header 级限流/审计 | **2026-07-28**（PR #4281）兼容旧版 | Apache-2.0，阿里云商业 SLA；v2.2.8（11-30） |
| | **Kong AI Gateway** | `ai-mcp-proxy` 四模式 + `deck openapi2mcp` | OAuth scope → 工具权限、Consumer Group ACL | Streamable HTTP（3.12+） | 核心开源 + **MCP 插件企业版**；3.14 |
| | **IBM ContextForge** | Virtual Server（REST/**gRPC 独有**） | RBAC、40+ 护栏插件、OTel、联邦 | 基线 2025-03-26 | Apache-2.0，**无公开商业支持**；v1.1.2 |
| **二档：能力齐备偏平台化** | Gravitee / WSO2 / APISIX | MCP Entrypoint / MCP Gateway / `openapi-to-mcp` 插件 | 有，但工具级深度治理多在企业版 | 2025-11-25 或更旧 | 开源 + 企业版分层 |
| **三档：非网关** | **Nacos** | 只声明工具，靠 Higress/Router 执行 | 无（ACL/限流/审计在 Higress） | — | 注册/声明层，不是数据面 |

**行业已收敛到统一范式**：所有产品都是"网关即 MCP 资源服务器（投射模式）"——用 OpenAPI 生成工具，工具调用翻译成后端 HTTP，网关持有下游凭据，禁止 token passthrough。这恰好验证了我们方案的技术方向是对的。

#### 但产品没有覆盖的，正是本方案第 5 节的核心

| 能力 | 成熟产品现状 | 本方案 |
|---|---|---|
| 参数改名/加减不改 schema | **均无**（工具随 OpenAPI 重新生成即变） | 稳定门面层 + 别名归一（5.1/5.2） |
| 变更时 Agent 不报错 | 无，靠客户端重拉 schema | 双缓冲 + `isError` 自愈（5.3/5.4） |
| frozen / auto 工具契约策略 | 无 | `contractMode`（5.6） |
| Eureka 深度适配 | Higress 支持 Eureka 服务发现，但 `enableMCPServer` **仅 nacos3 来源**（issue #3876） | 自研 Eureka 适配层 |

#### 对决策的诚实建议

1. **若目标是快速上生产**：直接评估 **Higress**（你们有 Eureka，但没有 Nacos 的话先用它的 `openapi-to-mcp` 独立转换，服务发现走 Eureka 路由），比自研省一个数量级的工作量。治理能力、协议跟进、商业支撑都现成。
2. **若已有 Kong / 过审计是硬需求**：用 Kong AI Gateway 3.14+，注意企业版授权和"API-key 规范会静默生成无权限工具"这个坑。
3. **只有当你确实需要"参数演进不打扰 Agent"这套精细机制，且现有产品无法满足时**，自研才有价值——这是差异化点，不是重复造轮子。
4. **务实路线**：产品打底 + 在工具契约层做一层薄封装（我们第 5 节的门面层可以做成 Higress/Kong 前面的适配层），而不是从零重写网关数据面。

> 数据来源：各产品官方文档/博客 + ToolMesh 2026 MCP gateway 盘点 + ZOOZ 500 APIs 实战，2026-12-09 核实。

### 2.2 开源版弊端与企业版功能的可替换性（2026-12 核实）

#### Higress 开源版

**实际短板（不是"没治理"，而是这些）：**

- **MCP 子能力只有 Tools 基线**：官方 v2.2.4 声明 MRTR、Tasks、Subscriptions、Resources、Prompts、MCP Apps、**完整 OAuth 均未覆盖**。你们场景只用 Tools，影响可控。
- **无公开性能基准**：开源版没有官方压测数据，商业 SLA（99.95%）才依托阿里云。大流量要自己压测。
- **Eureka 场景硬伤**：`enableMCPServer` 仅支持 `nacos3` 类型服务来源；Eureka 只做服务发现路由，拿不到 MCP Server Hosting（issue #3876 未解）。**这是它对你场景最实质的不足**。
- **版本兼容负担**：新插件虽兼容 2024-11-05 / 2025-03-26 / 2025-06-18，但 `protocolStrategy` 要显式选 legacy/modern/auto，多版本客户端并存时需测。

**企业版有、开源版可通过现有能力补的：**

| 企业版能力 | 开源替代路径 |
|---|---|
| 工具级鉴权/限流 | ✅ 已可：`Mcp-Name` Header 接现有插件，无需商业版 |
| 完整 OAuth | ⚠️ 需自建 IdP（Keycloak 等）接 OIDC 插件 |
| 商业 SLA | ❌ 无法替代，属于服务承诺不是功能 |

#### Kong 开源版

**实际短板（比 Higress 严重）：**

- **核心插件收费**：`ai-mcp-proxy` 是 **AI Gateway Enterprise 专属**，Kong Gateway OSS 装不上。REST→MCP 这条路在开源版走不通。
- **自建控制面拿不到新对象**：只能拿到插件，拿不到 AI Gateway 2.x 的 `ai_gateway_mcp_servers` 实体和 per-tool rate limit。
- **AI Gateway 2.x on-prem 仍 Tech Preview**：K8s Operator 未 GA，生产上 K8s 部署有风险。
- **协议/能力缺口**：不支持 multipart/XML、结构化输出、工具变更主动通知、跨实例会话共享、WebSocket/gRPC 上游、MCP 请求的 AI Guardrails。
- **已知坑（社区实测）**：API-key 规范会**无任何警告地生成无权限、无鉴权路由的工具**；Consumer Group ACL 少配一个设置会静默拒绝所有 Agent；Pings 也计入请求数。

**企业版功能能否开源替换：**

| 企业版能力 | 开源替代路径 | 代价 |
|---|---|---|
| `ai-mcp-proxy` REST→MCP | ✅ **换 Higress mcp-server 插件**（Apache-2.0，能力对等且协议更新更快）；或 IBM ContextForge / APISIX openapi-to-mcp | 换网关，或叠加一层 |
| OAuth scope → 工具权限 | ⚠️ 自建 Keycloak + 工具级 ACL 中间件；或用 ContextForge RBAC | 自己写映射逻辑 |
| AI Guardrails / PII Sanitizer | ✅ ContextForge 40+ 插件护栏；或自研输出脱敏 | 需拼装 |
| Consumer Group / 计费 | ⚠️ 自研计量 + 限流插件 | 工作量中等 |
| MCP Registry（tech preview） | ✅ ContextForge Registry 或 Nacos 3.x Registry | 换组件 |
| Konnect 托管控制面 | ⚠️ 自建控制面（功能缩水）；或 Docker Compose on-prem | 失去 2.x 新对象 |
| Enterprise SLA 99.9% / FIPS 140-3 | ❌ 无法替代 | 合规硬需求只能买 |

#### 一条判断原则

**能用开源替换的，是"功能"；不能替换的，是"SLA、合规认证、托管运维"。** 所以：

- 若缺的是 REST→MCP 转换、工具 ACL、护栏这类**功能** → 用 Higress（首选）或 ContextForge 替换 Kong 企业版完全可行，甚至协议跟进更快
- 若缺的是 FIPS 140-3、审计取证、99.9% SLA、托管控制面这类**非功能需求** → 开源替换不了，只能买
- **混合策略最务实**：Higress 开源版打底（承载 Tools 基线 + 工具级治理），只在确实需要企业能力（如完整 OAuth、审计）的那一两层引入商业组件，不必整体买单

> 数据来源：Kong AI MCP Proxy 官方文档（plugin 页，含 Scope of support 与前置条件）、Kong AI Gateway 2.x 文档、Higress MCP Server 2026-07-28 适配博客（PR #4281）、Higress openapi-to-mcp 工具说明、ZOOZ 500 APIs 实战，2026-12-09 核实。

### 2.3 Nacos 下游服务 API 变更，会不会实时同步到 Agent

**先分清两种"变更"，答案完全相反**——这是最容易被"动态生效"这个宣传语误导的地方。

| 变更类型 | 谁改的 | 会不会自动同步到 Agent | 依据 |
|---|---|---|---|
| **A. MCP 工具声明变更**（描述、参数定义、Tools 开关） | Nacos 控制台 / 自动注册框架 | ✅ **会，运行时动态生效** | Nacos 官方："工具描述、参数定义等元信息支持运行时热更新，无需重启服务"；"Tools 动态开关…无需重启" |
| **B. 下游 REST 服务本身的 API 变更**（增删参数、改 URL、改字段） | 后端服务团队改代码 | ❌ **不会** | Nacos 只存工具声明（requestTemplate/responseTemplate），没有从下游 OpenAPI 自动反向更新声明的机制 |

#### A 类的传播链路（会实时）

Nacos 3.0+ 通过 **gRPC 订阅**（Higress 需能访问 Nacos 的 8848 + **9848** 端口）推送变更给 Higress：

```
Nacos 控制台改工具描述/开关
  → Nacos 通过 gRPC 长连接推送配置变更
  → Higress mcp-server 插件更新工具定义
  → 客户端感知（见下方两个通道）
```

**但有两个前提必须注意：**

1. **"动态生效"是对"MCP Server 自己"（Spring AI Alibaba / Nacos MCP Wrapper）说的**——Nacos 文档原文是"相关修改将会在运行时中动态应用到 MCP Server 中"。对于"Nacos 声明 + Higress 代理"这套组合，Higress 侧的感知依赖 gRPC 订阅，官方文档只说"配置快速完成、更新验证极其快速"，**没有承诺秒级 SLA**，实测延迟要自己验证。
2. **客户端是否重拉工具列表是另一回事**。MCP 的 `notifications/tools/list_changed` 是**空信号**，客户端收到后自己重新调 `tools/list`。Higress 新版（2026-07-28 协议）会把工具名放进 `Mcp-Name` Header，但**公开文档未明确承诺"工具定义变了一定发 list_changed"**——旧客户端或没声明 `listChanged` 能力的客户端，只能靠 `ttlMs` 缓存到期重拉。

#### B 类的真相（不会）—— 这是你的核心风险

**下游 REST 服务的 API 改了，Nacos 里的 MCP 声明不会自动跟着变**。因为：

- Nacos MCP 管理的本质是"**手工声明**"：`requestTemplate.url` + `argsToUrlParam` 等字段是人在控制台填的（见验证示例），不是从下游 `/v3/api-docs` 自动抓的
- 声明里没有任何机制去订阅下游服务的 OpenAPI 变更
- 所以后端把 `/xxx/list.json` 的参数 `a` 改名 `b`，Nacos 声明和 Higress 工具 schema 都**保持原样**，Agent 照旧按旧 schema 调用 → **报错**

这正好回到 4.4 / 5 节的问题：要感知 B 类变更，必须外加一层变更检测（CI 导出 OAS + oasdiff，或轮询 spec hash），再驱动 Nacos 声明或 Higress 配置更新。**产品本身不提供这个闭环。**

> 补充：Nacos 3.3 的草稿→审核→发布生命周期，改定义要"创建新版本草稿并发布"，"运行中的服务如何感知变更取决于接入组件"——即发布流程本身也引入了延迟，不是改完即生效。

### 2.4 自研开源产品的可行性：定位必须改（2026-12-09 核实）

**问题**：以 Eureka 为基础、把 Nacos 也支持进来，做一个开源 MCP 网关对标 Higress，是否可行？

**结论**：技术上完全可行，但"对标 Higress"是错误定位。正确的是做**注册中心原生的 MCP 网关**——这是当前所有主流产品共同的空白，也是唯一能站住脚的差异化。

#### 赛道现状：比之前判断的拥挤得多

上一轮盘点的产品之外，核实中又发现三个此前遗漏的重要项目：

| 产品 | Star（2026-12） | 许可 / 归属 | 定位 | 服务发现 |
|---|---|---|---|---|
| **agentgateway** | 约 6.3k | Apache-2.0 / Linux Foundation | LLM + MCP + A2A 一体，CEL 策略引擎，OpenAPI→MCP | K8s Gateway API / 静态配置，**无 Eureka/Nacos 消费** |
| **Unla**（原 mcp-ecosystem/mcp-gateway） | 约 2.3k | MIT / AmoyLab | Go 编写，REST→MCP，YAML 配置 + 管理 UI + 热加载 | 静态配置，无注册中心集成 |
| **Bifrost** | 约 9.8k | Apache-2.0（部分企业版） | LLM 网关 + MCP，虚拟 key / 预算 | 静态配置 |
| IBM ContextForge | 约 4.9k | Apache-2.0 | REST/gRPC→MCP，中心 registry，Redis联邦 | 静态注册 |
| Docker MCP Gateway | 约 1.6k | MIT | 开发者本机隔离运行 | 不理解注册中心 |
| Microsoft MCP Gateway | 约 0.9k | MIT | K8s StatefulSet，控制面 REST API | Azure / AKS 为中心 |
| AnythingMCP | 约 0.5k | AGPL-3.0 | 265 个企业连接器，零代码转换 | 静态配置 |
| MetaMCP | — | 已归档（2026-11） | 项目死亡，勿参考 | — |

**判断**：通用 MCP 网关这条赛道已经拥挤，"做一个更好的 Higress"没有生态位。Higress 背后是阿里 + Istio/Envoy + K8s Ingress，agentgateway 背后是 Linux Foundation + CEL 策略体系，纯从零做全功能网关无法与之竞争。

#### 真正的空白生态位

所有上述产品有一个共同缺口：**都不是"注册中心原生"的**。它们要求你手工配 YAML、给 OpenAPI 地址、或在 K8s 里声明资源；没有一个把"从 Eureka / Nacos 的服务注册表自动发现服务 → 自动抓 OpenAPI → 生成 MCP 工具 → 治理"做成一等公民。

具体到 Eureka：

- agentgateway / Unla / ContextForge / Kong / Bifrost —— **完全不支持 Eureka**
- Higress —— 支持 Eureka 做服务发现路由，但 `enableMCPServer` 仅 `nacos3` 来源（issue #3876 未解），拿不到 MCP Hosting
- go-micro MCP Gateway —— 支持 Consul（Helm chart），不支持 Eureka/Nacos
- ai-mcp-bridge —— 唯一同时支持 Eureka/Nacos/Consul/ZK 的 REST→MCP 项目，但仅 12 star、最后推送 2026-01，不可作为生产依赖

所以"Eureka 优先 + Nacos 兼容 + 参数演进免打扰（第 5 节）"这个组合是真空。注意这是**窄而深的生态位**，不是通用网关。

#### 定位建议（三档，按推荐度排序）

1. **注册中心原生 MCP 网关**（推荐）
   一句话定位："把你注册中心里的 REST 服务，零改动变成受治理的 MCP 工具"。
   - 核心能力：Eureka 一等公民 + Nacos 3.x 兼容 + OpenAPI 自动发现 + 变更感知闭环 + 稳定门面层
   - 不碰：LLM 路由、A2A、WAF、Ingress、K8s Controller
   - 对标对象不是 Higress，而是 Higress 的 `openapi-to-mcp` + Nacos 联动这一段

2. **Higress/Nacos 的增强插件**（次推荐）
   不自研网关数据面，而是做 Higress 的 Wasm 插件或独立 sidecar，专门补 B 类变更闭环和参数演进门面层。工作量小一个数量级，但受制于 Higress 的 `enableMCPServer` 限制。

3. **全功能开源网关对标 Higress**（不推荐）
   需要重做 Ingress 控制器、服务发现、Wasm 沙箱、可观测、策略引擎。Higress 多年积累 + 阿里资源，单点突破打不过。除非有团队和长期投入承诺。

#### 三个必须先想清楚的现实问题

1. **Eureka 是存量市场且在萎缩**。Spring Cloud 新项目大量转向 Nacos，Eureka 的增量有限。如果做"Eureka 优先"，天花板受限于存量改造需求；建议产品叙事是"Eureka 存量 + Nacos 增量"双栈，否则投进去没人用。

2. **开源成功不取决于技术**。上面 star 数说明：做得好的也就几千 star，而同类项目大量死亡（HarrisonCN 1 star、lingya-ai 0 star、ai-mcp-bridge 12 star、MetaMCP 归档）。要问自己：这是**内部自用顺带开源**，还是要做一个有运营目标的开源产品？前者按本方案第 6 节 PoC 走即可，不必纠结定位；后者需要投入文档、社区、版本节奏，是另一件事。

3. **与 Nacos 3.x 的边界要划清**。Nacos 自己就在做 MCP Registry + 自动注册，如果你"支持 Nacos"只是接它的服务发现，价值有限；如果你的价值是"从 Nacos 服务自动生成 MCP 工具 + B 类变更闭环"，那才是 Nacos 官方没做的部分（见 2.3）。

---

## 三、参考架构

```
AI Agent (MCP Client)
    │  Streamable HTTP + API Key
    ▼
┌───────────────── 自研 MCP 网关 ─────────────────┐
│  ① MCP 协议层    ② 转换层       ③ Eureka 适配层  ④ 治理层  │
│  Streamable HTTP  OAS→MCP YAML   /eureka/apps   认证/ACL  │
│  JSON-RPC 端点    req/resp 模板  实例+metadata   限流/审计  │
│                                │              │
│           工具目录（白名单 / 精选）  Redis（仅 SSE 可选）  │
└──────────────────────────────────────────────────┘
    │ 拉实例 + OpenAPI 地址                  │ tools/call → HTTP
    ▼                                        ▼
Eureka Server                          存量 REST 服务
```

### 网关职责边界（数据面 + 控制面）

网关的唯一职责：**在 Agent 和存量 REST 服务之间，做一层"受控的协议与治理适配"**。它不是注册中心、不是业务编排器，也不碰模型。按调用路径分成两层：

#### 数据面 — 每次 `tools/call` 都要经过

| 职责 | 内容 | 自研 / 复用 |
|---|---|---|
| ① MCP 协议接入 | Streamable HTTP + JSON-RPC，`tools/list` / `tools/call` | 复用 SDK（Spring AI MCP） |
| ② 认证与鉴权 | 下游认证（API Key/JWT）、工具级 ACL、禁止 Token passthrough | **自研（治理核心）** |
| ③ 工具发现与过滤 | 按角色返回白名单工具、`contractMode` 冻结/自动策略 | 自研 |
| ④ 请求转换与路由 | inputSchema → 后端请求（模板渲染、别名归一、默认值注入） | 复用 Higress YAML 格式 |
| ⑤ 工具执行 | 实例选择、发 HTTP、响应脱敏/裁剪 | 自研 + 复用模板 |
| ⑥ 韧性 | per-tool 限流、熔断、超时、重试、结构化错误自愈 | 自研 |

#### 控制面 — 配置与变更路径

| 职责 | 内容 | 自研 / 复用 |
|---|---|---|
| ⑦ 服务发现适配 | 轮询 `/eureka/apps`、实例健康、metadata、多节点 failover | 自研 |
| ⑧ 契约获取与生成 | 抓 `/v3/api-docs`、`openapi-to-mcp` 生成 base | 复用 CLI |
| ⑨ 变更感知与分级 | CI 事件 / 轮询 hash、`oasdiff` 分三级 | 复用 oasdiff |
| ⑩ 配置合成与热加载 | base+overlay、双缓冲、`list_changed` 通知 | 自研 |
| ⑪ 审计与可观测 | 调用日志（脱敏）、metrics、tracing | 自研 |

#### 明确不做的事

- **不做服务注册**：Eureka 仍是唯一注册中心，网关只是消费方
- **不改业务代码**：存量 REST 服务保持原样
- **不做模型调用与业务编排**：那是 Agent / 工作流层的事
- **不做通用流量治理**（TLS 终止、WAF 等）：可由前置网关承担，避免职责重叠

> 一句话记法：**数据面管"每一次调用"，控制面管"配置怎么变"；中间那条治理主线（认证、ACL、限流、审计）是必须自研的核心，也是"有控制地暴露"的落点**。

### ④ 治理层要点（治理主线已可开源实现）

> **判断修正（2026-12）**：早期对照表显示开源版 MCP 的 Tool 粒度鉴权/限流/可观测"暂无计划"，但 **2026-07-28 适配后（v2.2.4+ 默认插件），MCP 方法名和工具名已映射进 HTTP Header（`Mcp-Method` / `Mcp-Name`）**，开源用户可直接把 `Mcp-Name` 接入 Higress 现有可观测和限流插件，治理粒度从 `/mcp` 路径下沉到具体工具。"必须自研治理层"的前提已不成立，详见 2.2 节。

治理能力按以下清单落地（自研或由产品提供均可）：

- **下游认证**：Agent 用 API Key / JWT 连网关；禁止 Token passthrough
- **上游凭证隔离**：后端 API Key 存网关配置，模型永远看不到
- **工具级 ACL**：按 Agent / 角色决定 `tools/list` 返回哪些工具、`tools/call` 能否执行
- **工具精选**：按白名单暴露，避免工具爆炸撑爆上下文
- **限流熔断**：per-tool 限流，上游故障时熔断
- **输出脱敏**：响应回模型前过滤 PII / 密钥 / 超大响应
- **审计**：记录调用方、工具、参数（脱敏）、状态

---

## 四、关键难点与对策

### 1. OpenAPI 规范从哪来（Eureka 场景最大差异）

Nacos 3.x 有 MCP Registry 可直接声明工具，Eureka 只存实例和 metadata，没有工具描述。三条路：

| 来源 | 做法 | 适用 |
|---|---|---|
| Spring Boot Actuator | 从实例的 `/v3/api-docs` 抓取（Eureka metadata 里放管理端口） | 已有 springdoc 的服务，改动最小 |
| 构建产物 | CI 时导出 OpenAPI JSON 到制品库 | 规范稳定、发版可控 |
| 手写工具声明 | 参考 Nacos 的服务/工具/端点声明，人工维护 YAML | 接口少、需要精细语义 |

建议按服务灰度：先把 10~20 个高频只读接口用 Actuator 路径接入，验证效果后再扩。

### 2. SSE 会话保持

Higress 用 Redis pub/sub 解决 SSE 会话粘连。**建议直接上 Streamable HTTP（无状态）**，可以完全绕开这个复杂度。只有当客户端生态强制要求 SSE 时再引入 Redis。

### 3. Eureka 集群单点问题

Higress 至今只支持单个 `domain + port`（[issue #3876](https://github.com/higress-group/higress/issues/3876)，2026-05 提出，截至 2026-12 仍 open），集群需在前面加 SLB / Nginx。自研时直接照 Eureka Client 的 `defaultZone` 语义实现多节点 failover，比 Higress 现状更干净。

### 4. 源头 API 变更如何感知（自动同步 + 保留人工微调）

核心矛盾：**自动重新生成会覆盖上一轮的人工微调**。解法是把配置拆成三层，让机器和人各管各的：

| 层 | 内容 | 谁维护 | 变更策略 |
|---|---|---|---|
| **base（自动生成）** | CLI 从 OAS 生成的原始 MCP YAML：工具名、参数 schema、request/response 模板 | 机器 | 每次源头变更**整体覆盖** |
| **overlay（人工覆盖）** | 只存人工改过的字段：工具描述改写、隐藏工具、参数映射调整、白名单 | 人 | 永不自动生成，进 Git 走 code review |
| **产物（运行时加载）** | base + overlay 合并后的最终配置 | 构建流程 | 合成后由网关热加载 |

合成规则类似 Kustomize / Helm values：overlay 按工具名和字段名做 patch，只覆盖显式声明的字段。工具被源头删除时，overlay 里对应的孤儿条目要告警（不要静默丢弃）。

#### 变更检测：两条互补的通道

**通道 A — CI/CD 事件驱动（主，推荐）**

源头 API 的改动最终体现为代码提交，CI 里做契约校验是业界成熟做法（lint → breaking check → drift check）：

```
源码提交 / PR
  → CI 启动应用或读取 spec 文件，导出 OAS 3.0
  → oasdiff 对比新旧 spec，识别 breaking change
  → openapi-to-mcp 重新生成 base
  → 与 overlay 合成，产出 diff
  → 人工 review（高风险的 breaking change 必须确认）
  → 合并后发布产物 → 网关热加载
```

`oasdiff breaking` 可以区分"新增工具"（安全，可自动放行）和"删除/改参数"（breaking，需确认）。CI 里应配置 `breaking-ignore-file` 机制，每条豁免必须写明理由。

**通道 B — 运行时轮询兜底（辅）**

外部 API 或绕过 CI 的改动，靠轮询发现。业界已有成熟实现可参考：`SwaggerWatcher`（swagger-mcp）的做法是后台定期拉 spec，算 **normalized spec 的 SHA-256**，不匹配就判定变更，输出 +added / -removed / ~changed 的工具 diff，并通过 MCP 的 `send_tool_list_changed()` 通知客户端热更新。

注意 springdoc 默认开启文档缓存（`springdoc.cache.disabled=false`），轮询间隔要大于缓存 TTL，否则看到的可能是旧 spec。多实例场景下应只从一个稳定端点抓，或检查所有实例的 hash 一致性。

#### 热加载

产物更新后网关重载配置，**不重启、不断开 SSE 连接**（Higress 用 Wasm 插件无损热更新就是这个思路）。MCP 客户端侧通过 `notifications/tools/list_changed` 感知工具列表变化，重新拉取 `tools/list`。

#### 建议组合

- **内部可控的服务**：走通道 A，CI 驱动，变更可追溯、可 review
- **外部/不可控的 API**：走通道 B，轮询 hash + diff 日志 + 告警，自动更新 base 但 breaking change 只告警不自动发布
- 两条通道都汇入同一套"base + overlay → 产物 → 热加载"流程，不要分叉成两套配置体系

### 5. 参数变更不阻塞 Agent：分级 + 稳定门面 + 自愈

上一节解决"怎么感知变更"，这一节解决一个更要命的问题——**源头参数一改，MCP 层再走一遍版本+审批，Agent 在这段窗口里拿着旧 schema 调用就报错**。

先厘清前提：**"审批慢"和"Agent 报错"是两件事**。审批管的是工具定义的合规发布，Agent 报错的直接原因是"工具 inputSchema 与后端实际参数不一致"。用"加快审批"去解"Agent 报错"，方向就错了——正确做法是让绝大多数参数变更**根本不需要改 Agent 看到的 schema**。

#### 5.1 变更分三级，只有一级需要审批

| 级别 | 例子 | 处理方式 | 是否改 Agent schema | 是否审批 |
|---|---|---|---|---|
| **兼容变更** | 新增可选参数、新增响应字段、改 description | 门面层自动吸收，零操作 | 否 | 否 |
| **可适配破坏性** | 参数改名、类型收窄、位置调整 | 门面层别名映射 + 结构化错误 | 否 | 否（改映射，不改工具契约） |
| **语义变更** | 工具行为/含义变了、端点下线 | 新工具名 v2，新旧并存灰度 | 是（新增工具） | 是 |

关键：**参数改名不是语义变更**，是门面层改一行映射的事。真正需要"版本+审批+灰度"的只有语义变更，而这类变更一年也遇不到几次。

#### 5.1.1 加参数 / 减参数，到底要不要改 schema

先立一个规范事实：**`inputSchema` 是给 LLM 看的"使用说明"，不是网关的强制校验规则**。MCP 规范要求服务端自己校验输入（"Servers MUST validate all tool inputs"），工具调用的参数校验由 server 实现。因此网关在中间有完全的自由度做适配——schema 写什么决定"模型知不知道"，不决定"调用能不能过"。

| 源头变更 | 对 Agent 的影响 | 要不要改 schema | 门面层怎么 absorbing |
|---|---|---|---|
| **加可选参数** | 老调用不带也能过 | **不用改** | 后端给默认值，网关不暴露该字段；想暴露再改 |
| **加必填参数** | 老调用缺字段→报错 | **看情况**（见下） | 见下方四选项 |
| **减参数** | Agent 还在传旧字段 | **不用改** | 网关丢弃多余字段，不往后传 |
| **参数改名** | 老字段名失效 | **不用改** | 别名并存，内部归一 |

**加必填参数**是唯一需要认真对待的一类，四种处置手段（按推荐顺序）：

1. **后端给默认值** —— 最优。加字段但设默认值，老调用不带也能过，Agent schema 不动。
2. **网关补默认值** —— 后端要求必填但不给默认，网关在 requestTemplate 里注入固定值/上下文值（tenantId、traceId 等），Agent schema 不动。
3. **宽松接收 + 结构化错误** —— 网关暂时把该字段当可选，缺了就返回 `isError: true` 的说明性错误，让 LLM 自愈时补上。schema 可以先不改，靠自愈兜底。
4. **新增工具 v2** —— 只有当新参数改变了工具的语义时才这么做，走版本+审批。

**减参数**几乎总是安全的：网关静默丢弃 Agent 传来的多余字段即可（JSON 多字段后端一般忽略）。只有在后端开了严格 schema 校验（拒绝未知字段）时，才需要门面层显式过滤——这也是在网关做，Agent schema 仍不用改。

一句话：**改不改 schema 的判断标准是"老参数组合还能不能在门面层被翻译成合法后端请求"**，能翻译就不改 schema、只改映射；翻译不了才动契约。

#### 5.2 稳定门面层：把参数映射和工具契约解耦

Agent 看到的 `inputSchema` 是**稳定契约**，不随后端参数波动。后端参数到工具参数的映射放在 `requestTemplate` 层（Higress YAML 的成熟机制）：

```
工具契约层（Agent 可见，稳定）
  tool: queryOrder
  inputSchema: { orderId: string, includeItems: boolean }
        │  映射（改这里，不改上面）
        ▼
后端适配层（随 API 演进）
  GET /orders/{orderId}?withItems={includeItems}
  # 后端把 orderId 改名 order_no 时，只改这一行：
  GET /orders/{orderId}?withItems={includeItems}   →   header/query 别名映射
```

参数改名时支持**新旧别名并存**：门面层同时接受旧名和新名，内部归一到后端当前字段，给 Agent 一个迁移窗口，窗口结束再摘掉旧别名。这样 Agent 侧的 schema 从头到尾不用动。

#### 5.3 双缓冲：配置切换零空窗

变更发布采用**新旧配置并存**，不是原子替换：

1. 新配置加载后先进入 shadow 状态，与旧配置同时在线
2. 用旧 schema 的调用继续走旧映射，用新 schema 的走新映射
3. 观察一个 settlements 周期无异常，再摘掉旧配置

再配合 MCPspec 2026-07-28 新增的 `ttlMs` / `cacheScope` 缓存提示——`tools/list` 结果可以带 `ttlMs`（如 300000）告诉客户端缓存多久，`cacheScope=public` 允许共享缓存。工具契约真变了时，服务端用 `notifications/tools/list_changed` 主动推送，客户端立即重拉，不必等 ttl 到期。注意 2026-07-28 起 list 端点不再因连接而异、传输层无状态化，这反而简化了热更新——不需要维持长连接会话也能推送变更。

> 规范版本提醒：本方案早期按 2025-11-25 设计，最新协议已到 2026-07-28（无状态化、移除 session、`server/discover`、`ttlMs`/`cacheScope`、`subscriptions/listen` 替代 GET 订阅）。实现时应按目标客户端支持的版本选择，若客户端较旧则仍走 2025-11-25 的 `notifications/tools/list_changed`。

#### 5.4 结构化错误 + LLM 自愈：最后一道防线

即便做了门面层，仍可能有参数对不上的情况。**不要让 Agent 拿到裸 400 或直接超时**——这恰恰是用户说的"直接报错"。

MCP 规范区分两类错误，这里要用第二类 **Tool Execution Error**（`isError: true`），它专门设计给 LLM 自我修正：

```json
{
  "resultType": "complete",
  "content": [{ "type": "text", "text": "参数 orderId 已更名为 order_no，请改用新参数重试" }],
  "isError": true
}
```

规范明确：客户端 **SHOULD** 把 tool execution error 提供给 LLM 以支持 self-correction。网关在参数校验失败时，把"哪个参数错了、正确名字/格式是什么、能否自动映射"写进错误文本，Agent 下一轮就能自动改对重试——用户几乎无感。

配套的运行时兜底：
- **输入校验宽容化**：非破坏性变更加进 schema 时不要立刻设 `required`，先宽松运行一段时间
- **参数别名表可热更新**：改名映射存配置中心，改一行即时生效，不走发布流程
- **失败重试**：网关侧对"参数名找不到"类错误先查别名表自动重试一次，再决定是否返回错误

#### 5.5 审批到底管什么

审批不该卡在参数适配的热路径上。它只管三件事：

- **新增/下线工具**（工具集范围变化）
- **语义变更**（工具做什么变了，需要 v2 + 灰度）
- **权限变更**（哪个角色能看到哪些工具）

参数改名、类型调整、新增可选字段这类，走"改映射 + 自动同步"的快路径，不进审批队列。这样"有控制地暴露"和"Agent 不报错"就不矛盾了：控制点在工具集和语义层，参数层保持敏捷。

#### 5.6 OpenAPI 变化能否自动驱动 schema 更新（完整链路）

**能，而且这是前面几节的自然闭环。** 但要区分两件事，避免误解：

- **网关侧更新 schema**（配置产物）→ 由 4.4 节的检测机制驱动，完全可行
- **通知 Agent 侧更新 schema**（客户端缓存）→ 由 MCP 的 `notifications/tools/list_changed` 驱动

一个关键规范事实：**`list_changed` 通知不携带 schema 内容**，它只有一个空信号（2026-07-28 里带 `_meta.subscriptionId`）。客户端收到后**自己去重新调用 `tools/list`** 拉新 schema。所以这是"信号 + 拉取"两步，不是服务端直接推送新 schema。

完整链路：

```
源头 OpenAPI 变更
  → 检测（CI 事件 或 轮询 hash，见 4.4）
  → oasdiff 分级：compatible / breaking / semantic
  → 更新 base → 与 overlay 合成产物
  → 网关原子加载新工具定义（双缓冲，见 5.3）
  → 网关发 notifications/tools/list_changed 信号
  → 客户端收到信号 → 重新调用 tools/list → 拿到新 schema
```

#### 三个必须注意的实现细节

1. **不是所有变更都该触发 schema 更新**。按 5.1 的判定：加可选参数/减参数/改名走门面层映射，**schema 不动、也就不必发通知**；只有真正改了 `inputSchema`（如加必填字段、语义变更）才需要走完整通知链路。否则频繁无意义的 `list_changed` 会让客户端反复重拉，浪费上下文和 token。

2. **客户端支持度参差**。`listChanged` 能力声明是可选的，旧客户端可能忽略通知。所以 `ttlMs` 缓存提示是必要的兜底——即使客户端没处理通知，缓存到期后也会重拉。两者配合：`list_changed` 做实时，`ttlMs` 做最终一致。2026-07-28 起 list 端点无状态化、不再 per-connection，通知走 `subscriptions/listen` 长流；旧版本（2025-11-25）走原有推送通道，需按目标客户端版本适配。

3. **客户端拿到新 schema 不等于 Agent 立刻按新的调用**。LLM 的上下文里可能还缓存着旧的工具描述，要等下一次会话或工具列表重新注入模型上下文。所以即使通知链路全通，5.4 的结构化错误自愈仍是必须的兜底——它覆盖"客户端已知新 schema、但模型这次还是用了旧参数"的时间差。

#### 与"稳定门面"哲学的统一

这两种策略不矛盾，是按工具分工的：

- **门面层冻结的工具**（核心/写操作/对外契约）→ schema 稳定，OpenAPI 变化只改映射，不发通知
- **自动同步的工具**（只读/内部/高频查询）→ schema 跟随 OpenAPI 自动更新，发 `list_changed`

在工具定义里加一个字段标识策略即可，例如 `contractMode: frozen | auto`：`frozen` 走稳定门面，`auto` 走自动同步。这样"有控制"和"够敏捷"在同一套系统里共存。

### 6. 工具爆炸

不要把所有服务的所有端点一次性转成工具。按业务域建多个 MCP Server 端点（或工具白名单），Agent 只看到当前任务需要的子集。

---

## 五、技术选型建议

| 路线 | 技术栈 | 优点 | 缺点 |
|---|---|---|---|
| **A. Java 栈（推荐给 Spring Cloud 团队）** | Spring Boot WebFlux + Spring AI MCP SDK + Eureka Client + 复用 `openapi-to-mcp` 产物 | 团队熟悉；Eureka 客户端原生；可复用 Spring Security 做治理 | Spring AI MCP HTTP 端点默认无鉴权，需自行加安全层；WebFlux 下社区安全模块支持有限 |
| **B. Go 轻量栈** | Go + Eureka REST API 轮询 + 自实现 Streamable HTTP MCP Server | 无 JVM 开销；并发好；适合纯网关定位 | 团队需有 Go 能力；Eureka 客户端逻辑要自己写 |

**建议 A**：治理层用 Spring Security + 自定义工具 ACL，比在 Go 里从零实现认证授权省事。

---

## 六、最小 PoC 步骤

1. 起一个 Eureka Server，注册 1~2 个带 springdoc 的 Spring Boot 服务
2. 写 Eureka 适配层：轮询 `/eureka/apps`，从 metadata 取 `/v3/api-docs` 地址
3. 用 `openapi-to-mcp` 把抓到的 OAS 转成 MCP YAML，人工微调工具描述
4. 用 Spring AI MCP SDK 暴露 Streamable HTTP 端点，`tools/list` 返回白名单工具
5. `tools/call` 时按工具配置生成 HTTP 请求打到选中实例
6. 加 API Key 认证 + 工具级 ACL + 审计日志
7. 用 MCP Inspector 验证工具发现和调用

**验收标准**：只读工具跑通、换实例不中断、未授权 Agent 看不到白名单外工具、审计日志可追溯。

---

## 七、风险清单

1. **正确性**：MCP 规范禁止 Token passthrough；自研时网关必须终结认证、用自己凭证调上游
2. **工作量低估**：治理层是主要成本，不是协议转换；Higress 商业版才有的 Tool 粒度能力你要自己补
3. **工具语义质量**：OpenAPI 里 description 写得差，模型就选错工具；必须允许在 YAML 层微调描述
4. **Eureka metadata 规范**：需要统一约定 metadata 里放 management port / OpenAPI 路径，否则适配层无法通用
5. **采用度参考**：`ai-mcp-bridge` 只有 12 star，`swagger-gateway-mcp` 周下载 11，都不要直接当生产依赖
6. **写操作风险**：第一阶段只暴露 GET / 只读工具；写操作单独建工具集并加审批
7. **协议版本对齐**：MCP 已迭代到 2026-07-28（无状态化、移除 session、`ttlMs`/`cacheScope`），但 many 客户端仍停留在 2025-11-25；实现前先确认目标客户端支持版本，避免用了新字段旧客户端不认
8. **参数变更误入审批**：参数改名/类型调整属门面层适配，不应走"版本+审批"慢路径；只有语义变更才需要，否则 Agent 在审批窗口期会因 schema 不匹配而报错

---

## 八、参考链接

- Higress openapi-to-mcp：https://github.com/higress-group/openapi-to-mcpserver ｜ 使用说明 https://higress.cn/blog/higress-gvr7dx_awbbpb_mpavtgoff5h3odvq/
- Higress MCP 服务管理（架构与能力对照表）：https://higress.io/blog/higress-gvr7dx_awbbpb_nvygddyr4wff1g5v
- Higress McpBridge 配置（Eureka 支持）：https://higress.cn/docs/latest/user/mcp-bridge/
- Eureka 集群支持 issue：https://github.com/higress-group/higress/issues/3876
- ai-mcp-bridge：https://github.com/xiaozhug/ai-mcp-bridge
- agentgateway（Linux Foundation，LLM+MCP+A2A，CEL 策略）：https://github.com/agentgateway/agentgateway
- Unla（Go，REST→MCP，YAML + UI + 热加载）：https://github.com/amoylab/unla
- 2026 MCP 网关横评（star / 许可 / 定位）：https://andrew.ooo/answers/best-mcp-gateways-2026
- swagger-gateway-mcp：https://www.npmjs.com/package/swagger-gateway-mcp
- SwaggerWatcher（轮询 + SHA-256 变更检测 + tool_list_changed）：https://himcp.cn/server/swaggerwatcher-mcp-server
- springdoc 配置项（缓存开关）：https://springdoc.org/properties
- OpenAPI CI 契约校验（oasdiff / breaking-ignore 模式）：https://github.com/oasdiff/oasdiff
- MCP 规范 2026-07-28 Tools（输入校验、`isError` 自愈、工具命名约定）：https://modelcontextprotocol.io/specification/2026-07-28/server/tools
- MCP 规范 2026-07-28 变更（`ttlMs`/`cacheScope`、无状态化、`subscriptions/listen`）：https://modelcontextprotocol.io/specification/2026-07-28/changelog
