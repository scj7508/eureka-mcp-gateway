package io.github.eurekamcp.demo;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模拟存量 REST 服务：订单查询。
 * 设计要点：description 写得具体，供后续转成 MCP 工具描述时模型能选对工具。
 */
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    @Operation(
            summary = "Query order by id",
            description = "Retrieve a single order by its order id, including items and status. "
                    + "Use when the user asks about one specific known order. "
                    + "To find orders by customer, use listOrdersByCustomer instead."
    )
    @GetMapping("/{orderId}")
    public Map<String, Object> getOrder(
            @Parameter(description = "Order id, e.g. ORD-1001", required = true)
            @PathVariable String orderId) {
        return Map.of(
                "orderId", orderId,
                "customer", "acme-corp",
                "status", "SHIPPED",
                "amount", 1280.50,
                "items", List.of("keyboard", "mouse")
        );
    }

    @Operation(
            summary = "Count orders",
            description = "Count orders in the demo system. Use when the user asks how many orders exist. "
                    + "This endpoint is intentionally exposed only through OpenAPI auto-generation."
    )
    @GetMapping("/count")
    public Map<String, Object> countOrders(
            @Parameter(description = "Optional status filter: DRAFT, PLACED, SHIPPED, DELIVERED")
            @RequestParam(required = false) String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("statusFilter", status == null ? "ALL" : status);
        result.put("count", status == null || status.equalsIgnoreCase("SHIPPED") ? 1 : 0);
        return result;
    }

    @Operation(
            summary = "List orders by customer",
            description = "List recent orders for a customer, capped at 50 results. "
                    + "Use when the user asks which orders a customer has, without a specific order id."
    )
    @GetMapping
    public List<Map<String, Object>> listOrdersByCustomer(
            @Parameter(description = "Customer email address", required = true)
            @RequestParam String customer,
            @Parameter(description = "Optional status filter: DRAFT, PLACED, SHIPPED, DELIVERED")
            @RequestParam(required = false) String status) {
        return List.of(
                Map.of("orderId", "ORD-1001", "customer", customer, "status", "SHIPPED", "amount", 1280.50),
                Map.of("orderId", "ORD-1002", "customer", customer, "status", "DELIVERED", "amount", 399.00)
        );
    }
}
