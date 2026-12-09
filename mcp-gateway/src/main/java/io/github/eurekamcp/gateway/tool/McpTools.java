package io.github.eurekamcp.gateway.tool;

import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * MCP 工具定义层：Agent 看到的稳定契约（inputSchema）。
 *
 * 每个方法对应配置里的一个工具，方法体只做一件事：委托 ToolExecutor。
 * 后端参数名、URL、实例选择都在配置 + ToolExecutor 里，不体现在这里。
 * 因此后端参数改名时，这里（Agent 契约）零改动。
 */
@Component
public class McpTools {

    private final ToolExecutor executor;

    public McpTools(ToolExecutor executor) {
        this.executor = executor;
    }

    @McpTool(name = "get_order",
            description = "Retrieve a single order by its order id, including items and status. "
                    + "Use when the user asks about one specific known order. "
                    + "To find orders by customer, use list_orders_by_customer instead.")
    public String getOrder(
            @McpToolParam(description = "Order id, e.g. ORD-1001", required = true) String orderId) {
        Map<String, Object> args = new HashMap<>();
        args.put("orderId", orderId);
        return toJson(executor.execute("get_order", args));
    }

    @McpTool(name = "list_orders_by_customer",
            description = "List recent orders for a customer, capped at 50 results. "
                    + "Use when the user asks which orders a customer has, without a specific order id.")
    public String listOrdersByCustomer(
            @McpToolParam(description = "Customer email address", required = true) String customer,
            @McpToolParam(description = "Optional status filter: DRAFT, PLACED, SHIPPED, DELIVERED", required = false) String status) {
        Map<String, Object> args = new HashMap<>();
        args.put("customer", customer);
        if (status != null) args.put("status", status);
        return toJson(executor.execute("list_orders_by_customer", args));
    }

    private String toJson(Map<String, Object> result) {
        // 简单 JSON 序列化，避免额外依赖；content 本身是后端返回的 JSON 字符串
        Object content = result.get("content");
        if (Boolean.TRUE.equals(result.get("isError"))) {
            return "{\"isError\":true,\"error\":" + quote(String.valueOf(result.get("error")))
                    + ",\"hint\":" + quote(String.valueOf(result.get("hint"))) + "}";
        }
        return content == null ? "{}" : String.valueOf(content);
    }

    private String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }
}
