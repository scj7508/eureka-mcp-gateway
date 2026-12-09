package io.github.eurekamcp.gateway.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.eurekamcp.gateway.config.GatewayProperties;
import io.github.eurekamcp.gateway.security.AgentContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP HTTP 层的轻量增强。
 *
 * 为什么不直接改 SDK：
 * - Spring AI 1.1.8 的 stateless MCP Server 在启动时缓存工具列表；
 * - 本过滤器在 HTTP/JSON-RPC 边界完成三件事：
 *   1) tools/list 注入 OAS 自动生成的工具；
 *   2) tools/list 按当前 Agent 的 allowedTools 过滤；
 *   3) tools/call 命中“仅生成工具”时直接转发到后端，不进入 SDK 静态工具表。
 *
 * 静态工具仍然由 SDK 注解扫描器处理，保持原行为不变。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class McpDynamicToolsFilter extends OncePerRequestFilter {

    private final ObjectMapper mapper = new ObjectMapper();
    private final GatewayProperties props;
    private final OpenApiToolCatalog catalog;
    private final ToolExecutor executor;

    public McpDynamicToolsFilter(GatewayProperties props, OpenApiToolCatalog catalog, ToolExecutor executor) {
        this.props = props;
        this.catalog = catalog;
        this.executor = executor;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/mcp") || !"POST".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        CachedBodyHttpServletRequest cachedRequest = new CachedBodyHttpServletRequest(request);
        JsonNode rpc;
        try {
            rpc = mapper.readTree(cachedRequest.getInputStream());
        } catch (Exception e) {
            chain.doFilter(cachedRequest, response);
            return;
        }

        String method = rpc.path("method").asText("");
        if ("tools/list".equals(method)) {
            filterToolsList(cachedRequest, response, chain);
            return;
        }
        if ("tools/call".equals(method)) {
            String toolName = rpc.path("params").path("name").asText("");
            GatewayProperties.Tool generated = catalog.get(toolName);
            if (generated != null && !isConfiguredTool(toolName)) {
                Map<String, Object> args = readArguments(rpc);
                Map<String, Object> execution = executor.execute(generated, args);
                writeJsonRpcResponse(response, rpc, toCallToolResult(execution));
                return;
            }
        }
        chain.doFilter(cachedRequest, response);
    }

    private void filterToolsList(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(response);
        chain.doFilter(request, wrapped);

        byte[] body = wrapped.getContentAsByteArray();
        if (body.length == 0) {
            wrapped.copyBodyToResponse();
            return;
        }

        boolean changed = false;
        try {
            JsonNode root = mapper.readTree(body);
            changed = applyToolVisibility(root);
            if (changed) {
                wrapped.resetBuffer();
                mapper.writeValue(wrapped.getOutputStream(), root);
                wrapped.setContentLength(wrapped.getContentAsByteArray().length);
            }
        } catch (Exception e) {
            // 解析失败时原样返回，避免影响 MCP 协议主链路
            wrapped.resetBuffer();
            wrapped.getOutputStream().write(body);
            wrapped.setContentLength(body.length);
        }
        wrapped.copyBodyToResponse();
    }

    private boolean applyToolVisibility(JsonNode node) {
        if (node.isArray()) {
            boolean changed = false;
            for (JsonNode child : node) changed |= applyToolVisibility(child);
            return changed;
        }
        if (!node.isObject()) return false;

        JsonNode result = node.path("result");
        JsonNode tools = result.path("tools");
        if (!result.isObject() || !tools.isArray()) return false;

        ArrayNode filtered = mapper.createArrayNode();
        for (JsonNode tool : tools) {
            if (allowed(tool.path("name").asText(""))) {
                filtered.add(tool);
            }
        }

        for (GatewayProperties.Tool tool : catalog.generatedTools().values()) {
            if (allowed(tool.name())) {
                filtered.add(toToolJson(tool));
            }
        }

        ((ObjectNode) result).set("tools", filtered);
        return true;
    }

    private ObjectNode toToolJson(GatewayProperties.Tool tool) {
        ObjectNode toolJson = mapper.createObjectNode();
        toolJson.put("name", tool.name());
        toolJson.put("description", safe(tool.description()));

        ObjectNode schema = toolJson.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");

        if (tool.schema() != null && tool.schema().properties() != null) {
            for (GatewayProperties.Param param : tool.schema().properties()) {
                ObjectNode property = properties.putObject(param.name());
                property.put("type", safe(param.type()).isEmpty() ? "string" : param.type());
                property.put("description", safe(param.description()));
                if (param.example() != null) {
                    property.set("example", mapper.valueToTree(param.example()));
                }
                if (param.required()) required.add(param.name());
            }
        }
        return toolJson;
    }

    private boolean allowed(String toolName) {
        GatewayProperties.Agent agent = AgentContext.get();
        return agent == null || agent.canCall(toolName);
    }

    private boolean isConfiguredTool(String toolName) {
        if (props == null || props.tools() == null) return false;
        return props.tools().stream().anyMatch(t -> toolName.equals(t.name()));
    }

    private Map<String, Object> readArguments(JsonNode rpc) {
        JsonNode arguments = rpc.path("params").path("arguments");
        if (!arguments.isObject()) return Map.of();
        return mapper.convertValue(arguments, new TypeReference<Map<String, Object>>() {});
    }

    private void writeJsonRpcResponse(HttpServletResponse response, JsonNode request, Map<String, Object> result)
            throws IOException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", request.has("id") ? mapper.convertValue(request.get("id"), Object.class) : null);
        envelope.put("result", result);

        response.setStatus(200);
        response.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(response.getOutputStream(), envelope);
    }

    private Map<String, Object> toCallToolResult(Map<String, Object> execution) {
        boolean isError = Boolean.TRUE.equals(execution.get("isError"));
        String text;
        if (isError) {
            text = "error=" + safe(String.valueOf(execution.get("error")))
                    + "; hint=" + safe(String.valueOf(execution.get("hint")));
        } else {
            text = safe(String.valueOf(execution.get("content")));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", text)));
        result.put("isError", isError);
        return result;
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    /** 读取一次请求体，后续链路仍可重复读取。 */
    private static final class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private CachedBodyHttpServletRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return input.read(); }
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener readListener) {}
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
