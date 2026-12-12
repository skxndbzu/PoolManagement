package com.poolguard.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import java.util.*;

abstract class AbstractHttpProjectAdapter implements ProjectAdapter {
    protected final RestClient client;
    protected final ObjectMapper mapper;
    protected final String model;
    private final boolean enabled;
    protected AbstractHttpProjectAdapter(ObjectMapper mapper, String url, String key, boolean enabled, String model) {
        this(mapper, url, key, enabled, model, Map.of("x-api-key", key));
    }
    protected AbstractHttpProjectAdapter(ObjectMapper mapper, String url, String key, boolean enabled, String model, Map<String, String> headers) {
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5)).build());
        // 留出响应处理余量，避免先于 CPR 的 180 秒答题期限中断请求。
        factory.setReadTimeout(java.time.Duration.ofSeconds(200));
        this.client = RestClient.builder().baseUrl(url).requestFactory(factory)
            .defaultHeaders(h -> headers.forEach(h::set)).build();
        this.mapper = mapper;
        this.enabled = enabled && !key.isBlank();
        this.model = model;
    }
    protected int successCode() { return 0; }
    public boolean enabled() { return enabled; }
    protected JsonNode json(HttpMethod method, String path, Object body) {
        requireEnabled();
        try {
            var request = client.method(method).uri(path).contentType(MediaType.APPLICATION_JSON);
            if (body != null) request.body(body);
            JsonNode root = request.retrieve().body(JsonNode.class);
            if (root == null || !root.has("data") || root.get("data").isNull()
                    || (root.has("code") && root.get("code").asInt(-1) != successCode())
                    || (root.has("success") && !root.get("success").asBoolean()))
                throw new AdapterException(projectCode() + " 管理接口响应格式无效");
            return root.get("data");
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 409 && path.contains("/poolguard/control"))
                throw new ControlConflictException(projectCode() + " 控制状态在操作期间发生变化，本次自动启停未执行");
            throw new AdapterException(projectCode() + " 管理接口 HTTP " + e.getStatusCode().value());
        } catch (AdapterException e) { throw e;
        } catch (Exception e) { throw new AdapterException(projectCode() + " 连接失败或超时"); }
    }
    protected void requireEnabled() {
        if (!enabled()) throw new AdapterException(projectCode() + " 尚未配置管理 API Key");
    }
    protected String accountEmail(String value) {
        if (value == null || value.isBlank()) return "未提供邮箱";
        return value.strip();
    }
    protected String id(JsonNode item) {
        String value = item.path("id").asText("");
        if (value.isBlank()) throw new AdapterException("账号目录缺少 ID");
        return value;
    }
    public Answer ask(String id, String model, String question) {
        requireEnabled();
        throw new AdapterException(capability());
    }
}
