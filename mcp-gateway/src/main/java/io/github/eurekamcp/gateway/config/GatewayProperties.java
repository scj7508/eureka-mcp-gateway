package io.github.eurekamcp.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

/**
 * 网关配置：工具白名单 + Agent 凭证 + 后端映射（稳定门面层）。
 *
 * 设计要点：
 * - tool.schema 是 Agent 看到的稳定契约，不随后端参数变化
 * - tool.backend 是内部映射，后端参数改名只改这里，schema 不动
 * - agent.allowTools 是工具级 ACL（"有控制地暴露"）
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(
        List<Agent> agents,
        List<Tool> tools,
        Eureka eureka,
        Openapi openapi
) {
    public record Agent(String id, String apiKey, List<String> allowTools) {
        public boolean canCall(String toolName) {
            if (allowTools == null || allowTools.isEmpty()) return false;
            return allowTools.contains("*") || allowTools.contains(toolName);
        }
    }

    public record Tool(
            String name,
            String description,
            InputSchema schema,
            Backend backend,
            boolean readOnly
    ) {}

    public record InputSchema(List<Param> properties) {}

    public record Param(String name, String type, String description, boolean required, Object example) {}

    public record Backend(
            String serviceId,
            String method,
            String path,
            Map<String, String> paramMapping,
            String openApiPath
    ) {}

    public record Eureka(String registryUrl, long pollIntervalMs) {}

    /** OpenAPI 自动生成工具目录的配置。只暴露显式 include 的 GET 接口，避免误开放写操作。 */
    public record Openapi(boolean enabled, long refreshIntervalMs, List<Expose> expose) {
        public record Expose(String serviceId, List<String> pathPatterns) {}
    }
}
