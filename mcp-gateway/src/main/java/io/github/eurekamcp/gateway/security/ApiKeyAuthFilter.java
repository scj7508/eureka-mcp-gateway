package io.github.eurekamcp.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.eurekamcp.gateway.config.GatewayProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;

/**
 * API Key 认证：MCP 端点前置安全边界。
 * Spring AI MCP starter 默认暴露未认证端点，必须在前面加这层（规范要求）。
 * 工具级 ACL 在 ToolExecutor 中基于 AgentContext 执行。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);
    private static final String HEADER = "X-API-Key";

    private final GatewayProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public ApiKeyAuthFilter(GatewayProperties props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI();
        // 保护 MCP 端点与网关管理端点；健康检查放行
        if (path.startsWith("/mcp") || path.startsWith("/gateway/")) {
            String key = req.getHeader(HEADER);
            GatewayProperties.Agent agent = props.agents() == null ? null : props.agents().stream()
                    .filter(a -> a.apiKey().equals(key)).findFirst().orElse(null);
            if (agent == null) {
                log.warn("Rejected unauthenticated MCP request from {}", req.getRemoteAddr());
                resp.setStatus(401);
                resp.setContentType("application/json");
                mapper.writeValue(resp.getWriter(), Map.of(
                        "jsonrpc", "2.0",
                        "error", Map.of("code", -32001, "message", "Invalid or missing API key")));
                return;
            }
            AgentContext.set(agent);
            try {
                chain.doFilter(req, resp);
            } finally {
                AgentContext.clear();
            }
        } else {
            chain.doFilter(req, resp);
        }
    }
}
