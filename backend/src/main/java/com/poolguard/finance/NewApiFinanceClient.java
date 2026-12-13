package com.poolguard.finance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;

/** Read-only access to New API's administrator endpoints. */
public final class NewApiFinanceClient {
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 250;
    private final ObjectMapper mapper;
    private final RestClient rest;
    private final String source;
    private final boolean enabled;

    public NewApiFinanceClient(ObjectMapper mapper, String url, String token, String adminUserId) {
        this.mapper = mapper;
        String baseUrl = url.strip().replaceAll("/+$", "");
        source = "new-api:" + digest(baseUrl);
        enabled = !token.isBlank();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build());
        factory.setReadTimeout(Duration.ofSeconds(12));
        rest = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).defaultHeaders(headers -> {
            if (enabled) headers.setBearerAuth(token);
            if (adminUserId.matches("[1-9][0-9]{0,15}")) headers.set("New-Api-User", adminUserId);
        }).build();
    }

    public String source() { return source; }
    public boolean enabled() { return enabled; }

    record Wallet(long id, long quota, String username) {
        Wallet(long id, long quota) { this(id, quota, null); }
    }
    record Redemption(long id, long userId, long quota, long at, int status, String fingerprint) {}
    record TopUp(long id, long userId, long at) {}
    record Usage(String key, long userId, long quota, String billing, long tokens, long at,
                 long channel, String model, boolean probe) {}
    record Audit(String key, Long userId, long actor, String action, long at, Long before, Long after) {
        boolean manualCredit() {
            return action.equals("user.quota_add") || (action.equals("user.quota_override")
                && (before == null || after == null || after > before));
        }
    }

    List<Wallet> wallets() {
        return list("/api/user/?sort_by=id&sort_order=desc", row -> Long.toString(positive(row, "id")),
            row -> new Wallet(positive(row, "id"), integer(row, "quota"), row.path("username").asText("").strip()));
    }

    List<Redemption> redemptions() {
        return list("/api/redemption/", row -> Long.toString(positive(row, "id")), row -> {
            int status = Math.toIntExact(positive(row, "status"));
            long user = integer(row, "used_user_id"), quota = integer(row, "quota"), at = integer(row, "redeemed_time");
            if (quota < 0 || status == 3 && (at <= 0 || user <= 0)) throw invalid();
            String key = row.path("key").asText("").strip();
            return new Redemption(positive(row, "id"), status == 3 ? user : 0, quota, status == 3 ? at : 0,
                status, key.matches("[a-f0-9]{32}") ? digest(key) : null);
        });
    }

    java.math.BigDecimal quotaPerUnit() {
        var value = read("/api/status").path("quota_per_unit");
        if (!value.isNumber() || value.decimalValue().signum() <= 0 || value.decimalValue().scale() > 8
            || value.decimalValue().precision() > 16) return null;
        return value.decimalValue();
    }

    List<TopUp> paidTopUps() {
        return list("/api/user/topup", row -> Long.toString(positive(row, "id")), row ->
            "success".equals(row.path("status").asText()) ?
                new TopUp(positive(row, "id"), positive(row, "user_id"), integer(row, "complete_time")) : null);
    }

    List<Usage> usage(long start, long end) {
        var events = list("/api/log/?type=2&start_timestamp=" + start + "&end_timestamp=" + end,
            null, row -> {
                long at = positive(row, "created_at");
                if (at < start || at > end || integer(row, "type") != 2) throw invalid();
                long id = positive(row, "user_id");
                long quota = integer(row, "quota");
                if (quota < 0) throw invalid();
                var other = metadata(row);
                JsonNode info = other.has("public") ? other.path("public") : other;
                String billing = info.path("billing_source").asText("");
                String request = row.path("request_id").asText("");
                String key = request.isBlank() ? "legacy:" + at + ":" + positive(row, "id")
                    : digest(request + ":" + id + ":" + at + ":" + row.path("upstream_request_id").asText()
                        + ":" + row.path("token_id").asText() + ":" + quota);
                long tokens = Math.addExact(integer(row, "prompt_tokens"), integer(row, "completion_tokens"));
                boolean probe = row.path("token_id").asLong(-1) == 0 && "Model test".equals(row.path("token_name").asText());
                return new Usage(key, id, quota, billing, tokens, at, row.path("channel").asLong(0),
                    row.path("model_name").asText(""), probe);
            });
        var seen = new HashSet<String>();
        for (var entry : events) {
            if (!seen.add(entry.key())) throw new ReadFailure("消费分页出现重复事件，无法确认完整性");
        }
        return events;
    }

    List<Audit> audit(long start, long end) {
        return list("/api/audit?category=operation&success=true&start_timestamp=" + start + "&end_timestamp=" + end,
            row -> row.path("event_id").asText(), row -> {
                String action = row.path("action").asText();
                var params = metadata(row).path("op").path("params");
                boolean relevant = switch (action) {
                    case "user.topup_complete", "redemption.add", "redemption.create", "redemption.update",
                         "redemption.delete", "redemption.delete_batch", "redemption.delete_invalid" -> true;
                    case "user.update", "user.create", "user.quota_add", "user.quota_override", "user.quota_subtract" -> true;
                    default -> false;
                };
                if (!relevant) return null;
                long target = params.path("target_user_id").asLong(params.path("id").asLong(0));
                return new Audit(digest(row.path("event_id").asText()), target > 0 ? target : null,
                    integer(row, "user_id"), action, positive(row, "created_at"),
                    params.path("from").canConvertToLong() ? integer(params, "from") : null,
                    params.path("to").canConvertToLong() ? integer(params, "to") : null);
            });
    }

    private JsonNode metadata(JsonNode row) {
        var other = row.path("other");
        if (!other.isTextual()) return other;
        if (other.asText().isBlank()) return mapper.missingNode();
        try {
            return mapper.readTree(other.asText());
        } catch (Exception e) {
            return mapper.missingNode();
        }
    }

    private <T> List<T> list(String path, Function<JsonNode, String> identity, Function<JsonNode, T> convert) {
        if (!enabled) throw new ReadFailure("未配置 New API 访问令牌或接入已关闭");
        List<T> results = new ArrayList<>();
        var seen = new HashSet<String>();
        long total = -1, received = 0;
        String separator = path.contains("?") ? "&" : "?";
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        for (int page = 1; page <= MAX_PAGES; page++) {
            if (System.nanoTime() > deadline) throw new ReadFailure("分页采集超过时限");
            JsonNode data = read(path + separator + "p=" + page + "&page_size=" + PAGE_SIZE);
            long expected = integer(data, "total");
            if (expected > MAX_PAGES * PAGE_SIZE) throw new ReadFailure("数据超过单次分页上限");
            if (expected < 0 || (total >= 0 && total != expected)) throw new ReadFailure("分页总数变化，稍后重试");
            total = expected;
            if (integer(data, "page") != page || integer(data, "page_size") != PAGE_SIZE) throw invalid();
            JsonNode items = data.path("items");
            if (total == 0 && items.isNull()) return results;
            if (!items.isArray() || items.size() != Math.min(PAGE_SIZE, total - received)) throw invalid();
            for (var row : items) {
                if (identity != null) {
                    String key = identity.apply(row);
                    if (key.isBlank() || !seen.add(key)) throw new ReadFailure("分页缺少唯一标识或有重复记录");
                }
                T item = convert.apply(row);
                if (item != null) results.add(item);
            }
            received += items.size();
            if (received == total) return results;
        }
        throw new ReadFailure("分页未完整读取");
    }

    private JsonNode read(String path) {
        try {
            JsonNode body = rest.get().uri(path).retrieve().body(JsonNode.class);
            if (body == null) throw invalid();
            if (!body.path("success").asBoolean(false)) {
                throw new ReadFailure("New API 拒绝读取，请检查令牌权限及版本");
            }
            if (!body.path("data").isObject()) throw invalid();
            return body.get("data");
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 403 && path.startsWith("/api/log/")) {
                try {
                    if ("ACCESS_TOKEN_SCOPE_DENIED".equals(mapper.readTree(e.getResponseBodyAsByteArray()).path("code").asText()))
                        throw new ReadFailure("New API 令牌缺少日志读取权限（log:read）");
                } catch (java.io.IOException ignored) {
                    // Some reverse proxies return their own 403 page.
                }
            }
            throw new ReadFailure("New API HTTP " + e.getStatusCode().value() + "，请检查接口、权限或限流");
        } catch (ReadFailure e) {
            throw e;
        } catch (Exception e) {
            throw new ReadFailure("New API 连接超时或返回无法解析");
        }
    }

    private static long integer(JsonNode row, String name) {
        var value = row.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
        return value.longValue();
    }

    private static long positive(JsonNode row, String name) {
        long value = integer(row, name);
        if (value <= 0) throw invalid();
        return value;
    }

    private static ReadFailure invalid() { return new ReadFailure("New API 数据字段或分页格式不完整"); }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static final class ReadFailure extends RuntimeException {
        ReadFailure(String message) { super(message); }
    }
}
