package io.github.eurekamcp.gateway.security;

import io.github.eurekamcp.gateway.config.GatewayProperties;

/** 当前请求的 Agent 身份，用 ThreadLocal 传递（MCP 工具执行与 HTTP 请求同线程） */
public final class AgentContext {

    private static final ThreadLocal<GatewayProperties.Agent> CURRENT = new ThreadLocal<>();

    public static void set(GatewayProperties.Agent agent) { CURRENT.set(agent); }
    public static GatewayProperties.Agent get() { return CURRENT.get(); }
    public static void clear() { CURRENT.remove(); }

    private AgentContext() {}
}
