package io.github.eurekamcp.gateway.tool;

import io.github.eurekamcp.gateway.audit.AuditService;
import io.github.eurekamcp.gateway.config.GatewayProperties;
import io.github.eurekamcp.gateway.discovery.EurekaRegistry;
import io.github.eurekamcp.gateway.security.AgentContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.*;

/**
 * 工具执行器：MCP 工具调用 -> 下游 REST 请求。
 *
 * 稳定门面层落地点：
 * - Agent 传入的参数名是稳定契约（schema 里定义）
 * - backend.paramMapping 把稳定参数名映射到后端实际参数名
 * - 后端参数改名时只改配置映射，不改 Agent 看到的 schema
 *
 * 治理：工具级 ACL + 只读约束 + 审计 + 结构化错误（供 LLM 自愈）。
 */
@Service
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final GatewayProperties props;
    private final EurekaRegistry registry;
    private final AuditService audit;
    private final OpenApiToolCatalog catalog;
    private final WebClient webClient = WebClient.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(2 * 1024 * 1024)).build();

    public ToolExecutor(GatewayProperties props, EurekaRegistry registry, AuditService audit,
                        OpenApiToolCatalog catalog) {
        this.props = props;
        this.registry = registry;
        this.audit = audit;
        this.catalog = catalog;
    }

    public Map<String, Object> findTool(String name) {
        GatewayProperties.Tool t = resolveTool(name);
        if (t == null) return null;
        return Map.of(
                "name", t.name(),
                "description", t.description(),
                "schema", t.schema(),
                "readOnly", t.readOnly()
        );
    }

    /** 返回所有工具（已按 Agent ACL 过滤） */
    public List<Map<String, Object>> listToolsForCurrentAgent() {
        GatewayProperties.Agent agent = AgentContext.get();
        return allTools().stream()
                .filter(t -> agent == null || agent.canCall(t.name()))
                .map(t -> Map.<String, Object>of(
                        "name", t.name(),
                        "description", t.description(),
                        "schema", t.schema(),
                        "readOnly", t.readOnly()))
                .toList();
    }

    /** MCP 注解工具使用：按工具名解析静态或 OAS 生成工具。 */
    public Map<String, Object> execute(String toolName, Map<String, Object> args) {
        GatewayProperties.Tool tool = resolveTool(toolName);
        if (tool == null) {
            return errorResult("Unknown tool: " + toolName
                    + ". Available: " + allTools().stream().map(GatewayProperties.Tool::name).toList());
        }
        return execute(tool, args);
    }

    /** 动态工具使用：直接执行已解析的工具定义。 */
    public Map<String, Object> execute(GatewayProperties.Tool tool, Map<String, Object> args) {
        return executeTool(tool, args);
    }

    /**
     * 执行工具调用。返回 Map 包装结果；异常时返回结构化的 isError 结果，供 LLM 自愈。
     */
    private Map<String, Object> executeTool(GatewayProperties.Tool tool, Map<String, Object> args) {
        long start = System.currentTimeMillis();
        String target = "-";
        String toolName = tool.name();
        try {
            // 1) 工具级 ACL
            GatewayProperties.Agent agent = AgentContext.get();
            if (agent != null && !agent.canCall(toolName)) {
                throw new ToolException("Agent '" + agent.id() + "' is not allowed to call tool '" + toolName + "'");
            }

            // 3) 参数校验（required）：MCP 层可能把缺失参数传成 null，必须同时判空
            if (tool.schema() != null && tool.schema().properties() != null) {
                for (GatewayProperties.Param p : tool.schema().properties()) {
                    Object v = args == null ? null : args.get(p.name());
                    if (p.required() && (v == null || (v instanceof String s && s.isBlank()))) {
                        throw new ToolException("Missing required parameter '" + p.name() + "': " + p.description()
                                + ". Please provide a valid value and call the tool again.");
                    }
                }
            }

            // 4) 选实例（Eureka）
            EurekaRegistry.ServiceInstance inst = registry.pick(tool.backend().serviceId());
            String base = inst.baseUrl();

            // 5) 参数映射（稳定名 -> 后端名）+ 路径渲染
            Map<String, Object> mapped = mapParams(tool, args);
            String template = tool.backend().path();
            String path = renderPath(template, mapped);

            // 6) 调用下游：必须用完整 URL，WebClient 没有 baseUrl 时相对 path 会打到 localhost:80
            org.springframework.util.MultiValueMap<String, String> query =
                    new org.springframework.util.LinkedMultiValueMap<>();
            mapped.forEach((k, v) -> {
                // 路径模板里的参数已被替换进 path，其余作为 query 参数
                if (!template.contains("{" + k + "}") && v != null) {
                    query.add(k, String.valueOf(v));
                }
            });
            java.net.URI uri = org.springframework.web.util.UriComponentsBuilder
                    .fromHttpUrl(base + path)
                    .queryParams(query)
                    .build().encode()
                    .toUri();
            target = uri.toString();

            String method = tool.backend().method().toUpperCase(Locale.ROOT);
            WebClient.RequestHeadersSpec<?> spec = webClient.method(
                            org.springframework.http.HttpMethod.valueOf(method))
                    .uri(uri)
                    .header("X-Gateway-Agent", agent == null ? "anonymous" : agent.id());

            String body = spec.retrieve()
                    .bodyToMono(String.class)
                    .timeout(Duration.ofSeconds(10))
                    .block();

            long cost = System.currentTimeMillis() - start;
            audit.record(toolName, args, target, 200, cost, null);
            return Map.of("isError", false, "content", body == null ? "" : body);

        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            audit.record(toolName, args, target, 500, cost, msg);
            log.warn("Tool call failed: tool={} err={}", toolName, msg);
            // 结构化错误 + 按错误类型给 LLM 自愈指引（规范要求 isError 交给模型自我修正）
            String hint;
            if (msg.startsWith("Missing required parameter")) {
                hint = "A required argument is missing. Re-read the tool's inputSchema and call again with that argument filled.";
            } else if (msg.startsWith("Unknown tool")) {
                hint = "The tool name is wrong. Call tools/list to see valid tool names, then retry.";
            } else if (msg.contains("not allowed")) {
                hint = "This agent has no permission for this tool. Do not retry; use an allowed tool or report the restriction.";
            } else if (msg.startsWith("No UP instance")) {
                hint = "The backend service has no healthy instance. Retry later or ask a human.";
            } else {
                hint = "The backend call failed. Check argument names/types against inputSchema and retry once.";
            }
            return Map.of("isError", true, "error", msg, "hint", hint);
        }
    }

    private List<GatewayProperties.Tool> allTools() {
        Map<String, GatewayProperties.Tool> byName = new LinkedHashMap<>();
        if (props.tools() != null) {
            props.tools().forEach(t -> byName.put(t.name(), t));
        }
        if (catalog != null) {
            catalog.generatedTools().forEach(byName::putIfAbsent);
        }
        return new ArrayList<>(byName.values());
    }

    private GatewayProperties.Tool resolveTool(String name) {
        if (name == null) return null;
        if (props.tools() != null) {
            GatewayProperties.Tool configured = props.tools().stream()
                    .filter(t -> name.equals(t.name())).findFirst().orElse(null);
            if (configured != null) return configured;
        }
        return catalog == null ? null : catalog.get(name);
    }

    private Map<String, Object> errorResult(String message) {
        String msg = message == null ? "Unknown error" : message;
        String hint = msg.startsWith("Unknown tool")
                ? "The tool name is wrong. Call tools/list to see valid tool names, then retry."
                : "The backend call failed. Check argument names/types against inputSchema and retry once.";
        return Map.of("isError", true, "error", msg, "hint", hint);
    }

    /** 稳定参数名 -> 后端参数名 */
    private Map<String, Object> mapParams(GatewayProperties.Tool tool, Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (args == null) return out;
        Map<String, String> mapping = tool.backend().paramMapping() == null
                ? Map.of() : tool.backend().paramMapping();
        args.forEach((k, v) -> {
            // 过滤 null：MCP 层会把未提供参数传成 null，不能转成后端参数
            if (v == null) return;
            String backendName = mapping.getOrDefault(k, k);
            out.put(backendName, v);
        });
        return out;
    }

    private String renderPath(String path, Map<String, Object> mapped) {
        String result = path;
        for (Map.Entry<String, Object> e : mapped.entrySet()) {
            result = result.replace("{" + e.getKey() + "}", String.valueOf(e.getValue()));
        }
        return result;
    }

    public static class ToolException extends RuntimeException {
        public ToolException(String message) { super(message); }
    }
}
