package com.poolguard.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestClient;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
@Profile("!demo")
public class NewApiAdapter extends AbstractHttpProjectAdapter {
    private final String endpointType;
    private final String baseUrl;
    public NewApiAdapter(ObjectMapper mapper,
            @Value("${poolguard.adapters.new-api.base-url:http://127.0.0.1:3000}") String url,
            @Value("${poolguard.adapters.new-api.internal-token:}") String key,
            @Value("${poolguard.adapters.new-api.enabled:true}") boolean enabled,
            @Value("${poolguard.adapters.new-api.endpoint-type:auto}") String endpointType) {
        super(mapper, url, key, enabled, "", Map.of("Authorization", "Bearer " + key));
        this.endpointType = endpointType;
        this.baseUrl = url.strip().replaceAll("/+$", "");
    }
    public String projectCode() { return "new-api"; }
    public String capability() { return "文字 API 渠道降智检测、隔离期间复检及回执恢复；需 New API PoolGuard 扩展和管理员个人访问令牌"; }
    public boolean supportsIsolationReceipts() { return true; }
    public void checkConnection() {
        var data = json(HttpMethod.GET, "/api/channel/?p=1&page_size=1&tag_mode=false", null);
        if (!data.path("items").isArray() || !data.path("total").isIntegralNumber())
            throw new AdapterException("New API 渠道目录响应无效");
        // Empty requests validate route/auth/permission without probing or changing a channel.
        for (String action : List.of("probe", "control")) {
            try {
                client.post().uri("/api/channel/poolguard/" + action)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(Map.of())
                    .retrieve().toBodilessEntity();
                throw new AdapterException("New API 管控接口校验异常");
            } catch (org.springframework.web.client.RestClientResponseException e) {
                if (e.getStatusCode().value() != 400)
                    throw new AdapterException("New API 管控接口 HTTP " + e.getStatusCode().value() + "，请检查扩展接口与令牌权限");
            } catch (AdapterException e) { throw e;
            } catch (Exception e) { throw new AdapterException("New API 管控接口连接失败或超时"); }
        }
    }
    private long channelId(String id) {
        if (!id.matches("[1-9][0-9]{0,17}")) throw new AdapterException("New API 渠道 ID 无效");
        return Long.parseLong(id);
    }
    public List<ExternalAccount> listAccounts() {
        var accounts = new ArrayList<ExternalAccount>();
        var seen = new HashSet<String>();
        long expectedTotal = -1;
        for (int page = 1; page <= 10000; page++) {
            var data = json(HttpMethod.GET, "/api/channel/?p=" + page + "&page_size=100&tag_mode=false&sort_by=id&sort_order=asc", null);
            var items = data.path("items");
            var total = data.path("total");
            if (!items.isArray() || !total.isIntegralNumber() || !total.canConvertToLong() || total.asLong() < 0
                    || data.path("page").asInt(-1) != page || data.path("page_size").asInt(-1) <= 0)
                throw new AdapterException("New API 渠道分页响应无效");
            if (expectedTotal >= 0 && expectedTotal != total.asLong()) throw new AdapterException("New API 渠道目录已变化，请重新同步");
            expectedTotal = total.asLong();
            for (var item : items) {
                if (!item.path("id").isIntegralNumber() || !item.path("status").isIntegralNumber())
                    throw new AdapterException("New API 渠道缺少 ID 或状态");
                String id = item.path("id").asText(); channelId(id);
                if (!seen.add(id)) throw new AdapterException("New API 渠道分页重复，请重新同步");
                int status = item.path("status").asInt();
                if (status < 1 || status > 3) throw new AdapterException("New API 渠道状态无效");
                var models = configuredModels(item);
                String name = item.path("name").asText("").strip();
                name = name.substring(0, name.offsetByCodePoints(0, Math.min(255, name.codePointCount(0, name.length()))));
                if (item.hasNonNull("group") && !item.path("group").isTextual())
                    throw new AdapterException("New API 渠道分组格式无效");
                String groups = item.path("group").asText("");
                accounts.add(new ExternalAccount(id, name.isEmpty() ? "渠道 #" + id : name, "", status == 1, models, status, groups));
            }
            if (accounts.size() == expectedTotal) return accounts;
            if (accounts.size() > expectedTotal || items.isEmpty()) break;
        }
        throw new AdapterException("New API 渠道目录未完整读取");
    }
    private List<String> configuredModels(JsonNode channel) {
        if (!channel.path("models").isTextual()) throw new AdapterException("New API 渠道模型清单无效");
        var models = Arrays.stream(channel.path("models").asText().split(",")).map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
        if (models.size() > 500 || models.stream().anyMatch(m -> m.length() > 200 || m.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))))
            throw new AdapterException("New API 渠道模型目录格式无效或超过 500 个模型");
        return models;
    }
    public List<String> refreshModels(String id) {
        return configuredModels(detail(id));
    }
    private JsonNode detail(String id) {
        var detail = json(HttpMethod.GET, "/api/channel/" + channelId(id), null);
        if (!id.equals(detail.path("id").asText())) throw new AdapterException("New API 渠道详情与请求不匹配");
        return detail;
    }
    public Map<String,Integer> qualityChannels(String group, String probeKey) {
        if (probeKey == null || probeKey.isBlank()) return Map.of();
        try {
            var result = RestClient.builder().baseUrl(baseUrl).build().get().uri("/api/log/token")
                .header("Authorization","Bearer "+probeKey).retrieve().body(JsonNode.class);
            var rows = result == null ? null : result.path("data");
            if(rows==null||!rows.isArray())return Map.of();
            Map<String,Integer> channels=new HashMap<>();
            for(var row:rows)
                if(group.equals(row.path("group").asText())&&!row.path("request_id").asText().isBlank())
                    channels.put(row.path("request_id").asText(),row.path("channel").asInt());
            return channels;
        } catch (RuntimeException e) { return Map.of(); }
    }
    @Override
    public Answer ask(String id, String model, String question) {
        long started = System.nanoTime();
        var data = json(HttpMethod.POST, "/api/channel/poolguard/probe",
            Map.of("channelId", channelId(id), "model", model, "prompt", question, "endpointType", endpointType));
        String text = data.path("text").asText("");
        String version = data.path("controlVersion").asText("");
        if (!id.equals(data.path("channelId").asText()) || !model.equals(data.path("model").asText())
                || !data.path("completed").isBoolean() || !data.path("completed").asBoolean()
                || !data.path("text").isTextual() || text.isBlank() || !validVersion(data))
            throw new AdapterException("New API 答题未完整完成或渠道、模型、控制版本不匹配");
        return new Answer(text, (int)Math.min(Integer.MAX_VALUE, (System.nanoTime()-started)/1_000_000), version);
    }
    public IsolationState isolationState(String id, String operationId) { return control(id, operationId, "inspect", null).state(); }
    @Override public IsolationReceipt isolationReceipt(String id,String operationId) {
        var receipt=control(id,operationId,"inspect",null);
        return new IsolationReceipt(receipt.state(),receipt.enabled());
    }
    public void isolate(String id, String operationId, String version) {
        if (version == null || !version.matches("[0-9]+")) throw new AdapterException("New API 答题缺少控制版本");
        try {
            if (control(id, operationId, "disable", version).state() == IsolationState.ISOLATED) return;
            throw new ControlConflictException("New API 未确认本次渠道隔离归属");
        } catch (ControlConflictException conflict) {
            try {
                var receipt = control(id, operationId, "inspect", null);
                if (receipt.state() == IsolationState.ISOLATED) return;
                if (receipt.state() == IsolationState.NONE && receipt.enabled()
                        && control(id, operationId, "disable", receipt.version()).state() == IsolationState.ISOLATED) return;
            } catch (AdapterException inspectFailure) {
                conflict.addSuppressed(inspectFailure);
            }
            throw new ControlConflictException("New API 控制状态在隔离确认期间发生变化，未覆盖远端状态");
        }
    }
    public void restoreIsolation(String id, String operationId) {
        if (control(id, operationId, "restore", null).state() != IsolationState.RESTORED)
            throw new ControlConflictException("New API 未确认本次渠道隔离已恢复");
    }
    private boolean validVersion(JsonNode data) {
        return data.path("controlVersion").isTextual() && data.path("controlVersion").asText().matches("[0-9]{1,19}");
    }
    private record ControlReceipt(IsolationState state, boolean enabled, String version) {}
    private ControlReceipt control(String id, String operationId, String action, String version) {
        var body = new HashMap<String, Object>();
        body.put("channelId", channelId(id)); body.put("operationId", operationId); body.put("action", action);
        if (version != null) body.put("expectedControlVersion", version);
        var data = json(HttpMethod.POST, "/api/channel/poolguard/control", body);
        if (!id.equals(data.path("channelId").asText()) || !operationId.equals(data.path("operationId").asText())
                || !data.path("enabled").isBoolean() || !validVersion(data))
            throw new AdapterException("New API 渠道隔离回执无效");
        IsolationState state;
        try { state = IsolationState.valueOf(data.path("state").asText().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw new AdapterException("New API 渠道隔离回执状态无效"); }
        boolean enabled = data.path("enabled").asBoolean();
        if ((state == IsolationState.ISOLATED && enabled) || ((state == IsolationState.NONE || state == IsolationState.RESTORED) && !enabled))
            throw new AdapterException("New API 隔离回执与渠道状态矛盾");
        return new ControlReceipt(state, enabled, data.path("controlVersion").asText());
    }
    public void setSchedulable(String id, boolean enabled) {
        var changed = json(HttpMethod.POST, "/api/channel/" + channelId(id) + "/status", Map.of("status", enabled ? 1 : 2));
        if (!changed.isBoolean() || !changed.asBoolean()) throw new AdapterException("New API 未确认人工启停已执行");
        var status = detail(id).path("status");
        if (!status.isIntegralNumber() || status.asInt() != (enabled ? 1 : 2)) throw new AdapterException("New API 未确认渠道启停状态");
    }
}
