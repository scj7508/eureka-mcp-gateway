package io.github.eurekamcp.gateway.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.eurekamcp.gateway.config.GatewayProperties;
import io.github.eurekamcp.gateway.discovery.EurekaRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * OpenAPI -> MCP tool catalog.
 *
 * 设计边界：
 * - 只抓取 Eureka 中显式配置 expose 的服务；
 * - 只转换 GET 操作，写操作需要另外接审批流；
 * - 生成工具作为“附加工具目录”，不覆盖 application.yml 里的稳定手工工具；
 * - 每次刷新做快照对比，新增/删除/必填变化/类型变化会分级记录。
 *
 * 这里生成的是网关内部工具定义，真正的 tools/list 注入与 tools/call 接管在
 * McpDynamicToolsFilter 中完成，避免改 Spring AI MCP SDK 内部实现。
 */
@Component
public class OpenApiToolCatalog {

    private static final Logger log = LoggerFactory.getLogger(OpenApiToolCatalog.class);
    private static final int MAX_CHANGES = 100;

    private final GatewayProperties props;
    private final EurekaRegistry registry;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);

    private volatile Map<String, GatewayProperties.Tool> generatedTools = Map.of();
    private final List<Change> changes = new CopyOnWriteArrayList<>();

    public OpenApiToolCatalog(GatewayProperties props, EurekaRegistry registry) {
        this.props = props;
        this.registry = registry;
    }

    @Scheduled(
            fixedDelayString = "${gateway.openapi.refresh-interval-ms:15000}",
            initialDelayString = "${gateway.openapi.refresh-interval-ms:15000}")
    public void refresh() {
        if (!enabled()) return;
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            Map<String, GatewayProperties.Tool> fresh = new LinkedHashMap<>();
            for (GatewayProperties.Openapi.Expose expose : exposes()) {
                List<EurekaRegistry.ServiceInstance> instances = registry.instances(expose.serviceId()).stream()
                        .filter(EurekaRegistry.ServiceInstance::isUp)
                        .toList();
                if (instances.isEmpty()) {
                    log.debug("OpenAPI refresh skipped: no UP instance for {}", expose.serviceId());
                    continue;
                }
                EurekaRegistry.ServiceInstance instance = instances.get(0);
                JsonNode root = fetchOpenApi(instance);
                if (root == null) continue;
                parseDocument(root, expose, instance, fresh);
            }
            compareAndRecord(generatedTools, fresh);
            generatedTools = Map.copyOf(fresh);
            log.debug("OpenAPI tool catalog refreshed: {} generated tools", generatedTools.size());
        } catch (Exception e) {
            log.warn("OpenAPI tool refresh failed: {}", e.getMessage());
        } finally {
            refreshing.set(false);
        }
    }

    public Map<String, GatewayProperties.Tool> generatedTools() {
        return generatedTools;
    }

    public GatewayProperties.Tool get(String name) {
        return generatedTools.get(name);
    }

    public List<Change> changes() {
        return List.copyOf(changes);
    }

    private boolean enabled() {
        GatewayProperties.Openapi openapi = props == null ? null : props.openapi();
        return openapi != null && openapi.enabled();
    }

    private List<GatewayProperties.Openapi.Expose> exposes() {
        GatewayProperties.Openapi openapi = props == null ? null : props.openapi();
        if (openapi == null || openapi.expose() == null) return List.of();
        return openapi.expose();
    }

    private JsonNode fetchOpenApi(EurekaRegistry.ServiceInstance instance) throws Exception {
        String path = instance.openApiPath() == null || instance.openApiPath().isBlank()
                ? "/v3/api-docs" : instance.openApiPath();
        String url = instance.managementBaseUrl() + path;
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            log.warn("Fetch OpenAPI failed: url={} status={}", url, response.statusCode());
            return null;
        }
        return mapper.readTree(response.body());
    }

    private void parseDocument(JsonNode root,
                               GatewayProperties.Openapi.Expose expose,
                               EurekaRegistry.ServiceInstance instance,
                               Map<String, GatewayProperties.Tool> fresh) {
        JsonNode paths = root.path("paths");
        if (!paths.isObject()) return;

        Iterator<Map.Entry<String, JsonNode>> it = paths.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            String path = entry.getKey();
            if (!matched(path, expose.pathPatterns())) continue;

            JsonNode getOperation = entry.getValue().path("get");
            if (!getOperation.isObject()) continue;

            String operationId = getOperation.path("operationId").asText("");
            if (operationId.isBlank()) operationId = path;
            String toolName = snake(expose.serviceId()) + "_" + snake(operationId);
            if (isConfiguredTool(toolName) || fresh.containsKey(toolName)) continue;

            List<GatewayProperties.Param> params = parseParams(getOperation.path("parameters"));
            Map<String, String> mapping = params.stream().collect(Collectors.toMap(
                    GatewayProperties.Param::name,
                    GatewayProperties.Param::name,
                    (a, b) -> a,
                    LinkedHashMap::new));

            String summary = getOperation.path("summary").asText("");
            String description = getOperation.path("description").asText("");
            String toolDescription = (summary + ". " + description).trim();
            if (toolDescription.isBlank()) toolDescription = "Call GET " + path;

            String openApiPath = instance.openApiPath() == null || instance.openApiPath().isBlank()
                    ? "/v3/api-docs" : instance.openApiPath();

            GatewayProperties.Tool tool = new GatewayProperties.Tool(
                    toolName,
                    toolDescription,
                    new GatewayProperties.InputSchema(params),
                    new GatewayProperties.Backend(
                            expose.serviceId(), "GET", path, mapping, openApiPath),
                    true);
            fresh.put(toolName, tool);
        }
    }

    private boolean matched(String path, List<String> patterns) {
        if (patterns == null || patterns.isEmpty()) return false;
        for (String pattern : patterns) {
            if (pathMatcher.match(pattern, path)) return true;
        }
        return false;
    }

    private List<GatewayProperties.Param> parseParams(JsonNode parameters) {
        List<GatewayProperties.Param> result = new ArrayList<>();
        if (parameters == null || !parameters.isArray()) return result;

        for (JsonNode p : parameters) {
            String in = p.path("in").asText("");
            if (!"path".equals(in) && !"query".equals(in)) continue;

            String name = p.path("name").asText("");
            if (name.isBlank()) continue;

            String type = p.path("schema").path("type").asText("");
            if (type.isBlank()) type = p.path("type").asText("string");

            result.add(new GatewayProperties.Param(
                    name,
                    type,
                    p.path("description").asText(""),
                    p.path("required").asBoolean(false),
                    null));
        }
        return result;
    }

    private boolean isConfiguredTool(String name) {
        if (props == null || props.tools() == null) return false;
        return props.tools().stream().anyMatch(t -> name.equals(t.name()));
    }

    private void compareAndRecord(Map<String, GatewayProperties.Tool> oldTools,
                                  Map<String, GatewayProperties.Tool> newTools) {
        for (String name : newTools.keySet()) {
            if (!oldTools.containsKey(name)) {
                addChange("INFO", "TOOL_ADDED", name, "New OpenAPI operation exposed as an MCP tool");
            }
        }
        for (String name : oldTools.keySet()) {
            if (!newTools.containsKey(name)) {
                addChange("BREAKING", "TOOL_REMOVED", name, "Tool no longer present in OpenAPI catalog");
            }
        }
        for (String name : newTools.keySet()) {
            GatewayProperties.Tool oldTool = oldTools.get(name);
            if (oldTool == null) continue;
            GatewayProperties.Tool newTool = newTools.get(name);
            if (signature(oldTool).equals(signature(newTool))) continue;
            analyzeParamChanges(name, oldTool, newTool);
        }
    }

    private void analyzeParamChanges(String toolName,
                                     GatewayProperties.Tool oldTool,
                                     GatewayProperties.Tool newTool) {
        Map<String, GatewayProperties.Param> oldParams = params(oldTool);
        Map<String, GatewayProperties.Param> newParams = params(newTool);

        for (String name : oldParams.keySet()) {
            if (!newParams.containsKey(name)) {
                addChange("BREAKING", "PARAM_REMOVED", toolName, "Parameter removed: " + name);
            }
        }
        for (String name : newParams.keySet()) {
            GatewayProperties.Param np = newParams.get(name);
            GatewayProperties.Param op = oldParams.get(name);
            if (op == null) {
                addChange(np.required() ? "BREAKING" : "INFO",
                        np.required() ? "REQUIRED_PARAM_ADDED" : "OPTIONAL_PARAM_ADDED",
                        toolName, "Parameter added: " + name);
                continue;
            }
            if (!op.required() && np.required()) {
                addChange("BREAKING", "REQUIRED_FLAG_CHANGED", toolName,
                        "Parameter became required: " + name);
            }
            if (op.required() && !np.required()) {
                addChange("INFO", "REQUIRED_FLAG_RELAXED", toolName,
                        "Parameter became optional: " + name);
            }
            if (!safe(op.type()).equalsIgnoreCase(safe(np.type()))) {
                addChange("BREAKING", "TYPE_CHANGED", toolName,
                        "Parameter type changed: " + name + " " + op.type() + " -> " + np.type());
            }
        }
    }

    private Map<String, GatewayProperties.Param> params(GatewayProperties.Tool tool) {
        if (tool.schema() == null || tool.schema().properties() == null) return Map.of();
        return tool.schema().properties().stream().collect(Collectors.toMap(
                GatewayProperties.Param::name, p -> p, (a, b) -> a, LinkedHashMap::new));
    }

    private String signature(GatewayProperties.Tool tool) {
        return params(tool).values().stream()
                .sorted(Comparator.comparing(GatewayProperties.Param::name))
                .map(p -> p.name() + ":" + safe(p.type()) + ":" + p.required())
                .collect(Collectors.joining("|"));
    }

    private void addChange(String severity, String type, String tool, String detail) {
        Change change = new Change(severity, type, tool, detail, Instant.now().toString());
        changes.add(0, change);
        while (changes.size() > MAX_CHANGES) {
            changes.remove(changes.size() - 1);
        }
        if ("BREAKING".equals(severity)) {
            log.warn("OAS_CHANGE severity={} type={} tool={} detail={}", severity, type, tool, detail);
        } else {
            log.info("OAS_CHANGE severity={} type={} tool={} detail={}", severity, type, tool, detail);
        }
    }

    private String snake(String value) {
        String result = value == null ? "" : value
                .replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .replaceAll("[^A-Za-z0-9]+", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_|_$", "")
                .toLowerCase(Locale.ROOT);
        return result.isEmpty() ? "tool" : result;
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    public record Change(String severity, String type, String tool, String detail, String timestamp) {}
}
