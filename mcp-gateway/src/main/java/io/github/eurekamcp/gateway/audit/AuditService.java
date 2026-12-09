package io.github.eurekamcp.gateway.audit;

import io.github.eurekamcp.gateway.config.GatewayProperties;
import io.github.eurekamcp.gateway.security.AgentContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;

/**
 * 审计日志：生产环境应写入独立审计存储（不可篡改、可检索）。
 * PoC 阶段用结构化日志输出，脱敏后打印。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger("AUDIT");

    public void record(String tool, Map<String, Object> args, String target, int status, long costMs, String error) {
        String agent = AgentContext.get() != null ? AgentContext.get().id() : "anonymous";
        // 脱敏：生产环境应按字段配置脱敏规则（手机号/证件/token 等）
        String safeArgs = mask(args);
        log.info("ts={} agent={} tool={} target={} status={} costMs={} args={} error={}",
                Instant.now(), agent, tool, target, status, costMs, safeArgs, error == null ? "-" : error);
    }

    private String mask(Map<String, Object> args) {
        if (args == null) return "{}";
        StringBuilder sb = new StringBuilder("{");
        args.forEach((k, v) -> {
            String s = String.valueOf(v);
            if (k.toLowerCase().matches(".*(token|secret|password|key).*") || s.length() > 64) {
                s = "***";
            }
            sb.append(k).append("=").append(s).append(", ");
        });
        return sb.append("}").toString();
    }
}
