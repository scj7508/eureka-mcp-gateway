package io.github.eurekamcp.gateway.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.eurekamcp.gateway.config.GatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Eureka 适配层：轮询 /eureka/apps，解析实例与 metadata。
 * 只支持 Eureka（按项目范围收窄），不兼容 Nacos。
 * 多节点 failover 在这里实现（比 Higress 单节点更强）。
 */
@Component
public class EurekaRegistry {

    private static final Logger log = LoggerFactory.getLogger(EurekaRegistry.class);

    private final GatewayProperties props;
    private final ObjectMapper jsonMapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    /** serviceId -> 实例列表 */
    private final Map<String, List<ServiceInstance>> cache = new ConcurrentHashMap<>();
    private final AtomicInteger rr = new AtomicInteger(0);
    private volatile long lastPoll = 0;

    public EurekaRegistry(GatewayProperties props) {
        this.props = props;
    }

    public record ServiceInstance(String host, int port, String status, String openApiPath, String managementPort) {
        public String baseUrl() {
            return "http://" + host + ":" + port;
        }
        /** Eureka metadata 中的 management.port 用于抓取 OpenAPI 契约；未配置时退化为业务端口。 */
        public String managementBaseUrl() {
            int mp = managementPort == null || managementPort.isBlank() ? port : Integer.parseInt(managementPort);
            return "http://" + host + ":" + mp;
        }
        public boolean isUp() {
            return "UP".equalsIgnoreCase(status);
        }
    }

    /** 取一个健康的实例（简单轮询），失败时抛异常由上层转成结构化错误 */
    public ServiceInstance pick(String serviceId) {
        refreshIfNeeded();
        List<ServiceInstance> up = cache.getOrDefault(serviceId, List.of()).stream()
                .filter(ServiceInstance::isUp).collect(Collectors.toList());
        if (up.isEmpty()) {
            throw new IllegalStateException("No UP instance for service: " + serviceId);
        }
        return up.get(Math.abs(rr.getAndIncrement()) % up.size());
    }

    public List<ServiceInstance> instances(String serviceId) {
        refreshIfNeeded();
        return cache.getOrDefault(serviceId, List.of());
    }

    private void refreshIfNeeded() {
        long interval = props.eureka() != null ? props.eureka().pollIntervalMs() : 5000L;
        if (System.currentTimeMillis() - lastPoll < interval) return;
        synchronized (this) {
            if (System.currentTimeMillis() - lastPoll < interval) return;
            doPoll();
            lastPoll = System.currentTimeMillis();
        }
    }

    private void doPoll() {
        String url = (props.eureka() != null ? props.eureka().registryUrl() : "http://eureka-server:8761")
                + "/eureka/apps";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("Eureka poll failed: status={}", resp.statusCode());
                return;
            }
            parseAndCache(resp.body());
        } catch (Exception e) {
            log.warn("Eureka poll error: {}", e.getMessage());
        }
    }

    /** 解析 Eureka JSON（/eureka/apps with Accept=application/json） */
    void parseAndCache(String body) {
        try {
            JsonNode root = jsonMapper.readTree(body);
            JsonNode apps = root.path("applications").path("application");
            Map<String, List<ServiceInstance>> fresh = new HashMap<>();
            for (JsonNode app : apps) {
                String serviceId = app.path("name").asText().toUpperCase(Locale.ROOT);
                JsonNode instNode = app.path("instance");
                if (instNode.isObject()) instNode = jsonMapper.createArrayNode().add(instNode);
                List<ServiceInstance> list = new ArrayList<>();
                for (JsonNode ins : instNode) {
                    String host = ins.path("hostName").asText();
                    int port = ins.path("port").path("$").asInt(80);
                    String status = ins.path("status").asText();
                    JsonNode meta = ins.path("metadata").path("item");
                    Map<String, String> metaMap = new HashMap<>();
                    if (meta.isArray()) {
                        for (JsonNode m : meta) metaMap.put(m.path("key").asText(), m.path("value").asText());
                    } else if (meta.isObject()) {
                        meta.iterator().forEachRemaining(m -> metaMap.put(m.path("key").asText(), m.path("value").asText()));
                    }
                    String mgmt = metaMap.getOrDefault("management.port", String.valueOf(port));
                    String oas = metaMap.getOrDefault("openapi.path", "/v3/api-docs");
                    list.add(new ServiceInstance(host, port, status, oas, mgmt));
                }
                fresh.put(serviceId, list);
            }
            cache.clear();
            cache.putAll(fresh);
            log.debug("Eureka cache refreshed: {} services", fresh.size());
        } catch (Exception e) {
            log.warn("Parse Eureka response error: {}", e.getMessage());
        }
    }
}
