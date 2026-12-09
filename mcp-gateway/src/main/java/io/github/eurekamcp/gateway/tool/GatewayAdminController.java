package io.github.eurekamcp.gateway.tool;

import io.github.eurekamcp.gateway.config.GatewayProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运维观察端点：看 OAS 自动生成了哪些工具、发生过哪些契约变化。
 * 通过 ApiKeyAuthFilter 保护，本地演示默认使用 demo-admin-key。
 */
@RestController
@RequestMapping("/gateway")
public class GatewayAdminController {

    private final OpenApiToolCatalog catalog;
    private final GatewayProperties props;

    public GatewayAdminController(OpenApiToolCatalog catalog, GatewayProperties props) {
        this.catalog = catalog;
        this.props = props;
    }

    @GetMapping("/tools")
    public List<Map<String, Object>> tools() {
        List<Map<String, Object>> result = new ArrayList<>();
        if (props.tools() != null) {
            props.tools().forEach(t -> result.add(describe(t.name(), t.description(), "configured", t.schema())));
        }
        catalog.generatedTools().values().forEach(t ->
                result.add(describe(t.name(), t.description(), "openapi-generated", t.schema())));
        return result;
    }

    @GetMapping("/tool-changes")
    public List<OpenApiToolCatalog.Change> changes() {
        return catalog.changes();
    }

    private Map<String, Object> describe(String name, String description, String source,
                                         GatewayProperties.InputSchema schema) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("description", description == null ? "" : description);
        item.put("source", source);
        List<Map<String, Object>> params = new ArrayList<>();
        if (schema != null && schema.properties() != null) {
            for (GatewayProperties.Param p : schema.properties()) {
                Map<String, Object> param = new LinkedHashMap<>();
                param.put("name", p.name());
                param.put("type", p.type());
                param.put("required", p.required());
                param.put("description", p.description() == null ? "" : p.description());
                params.add(param);
            }
        }
        item.put("parameters", params);
        return item;
    }
}
