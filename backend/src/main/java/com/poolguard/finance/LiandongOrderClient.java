package com.poolguard.finance;

import com.fasterxml.jackson.databind.JsonNode;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import com.poolguard.service.SmtpCredentialCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Component
final class LiandongOrderClient {
    private static final String CONFIG_KEY = "finance.liandong.merchant-token";
    private static final int PAGE_SIZE = 20;
    private static final int MAX_PAGES = 100;
    private final RestClient client;
    private final boolean serverConfigured;
    private final AppSettingRepository settings;
    private final SmtpCredentialCipher cipher;

    @org.springframework.beans.factory.annotation.Autowired
    LiandongOrderClient(@Value("${poolguard.finance.liandong.merchant-token:}") String token,
                         AppSettingRepository settings, SmtpCredentialCipher cipher) {
        this(createClient(token), !token.isBlank(), settings, cipher);
    }

    LiandongOrderClient(RestClient client, boolean configured) {
        this(client, configured, null, null);
    }

    private LiandongOrderClient(RestClient client, boolean configured, AppSettingRepository settings, SmtpCredentialCipher cipher) {
        this.client = client;
        this.serverConfigured = configured;
        this.settings = settings;
        this.cipher = cipher;
    }

    private static RestClient createClient(String token) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        return RestClient.builder().requestFactory(factory).baseUrl("https://wzyp.cn")
            .defaultHeaders(headers -> {
                if (!token.isBlank()) headers.set("Merchant-Token", token);
                headers.setOrigin("https://wzyp.cn");
                headers.set("Referer", "https://wzyp.cn/merchant/order/list");
            }).build();
    }

    boolean configured() { return serverConfigured || settings != null && settings.existsById(CONFIG_KEY); }

    void verifyAndSave(String token) {
        if (token == null || !token.matches("[A-Za-z0-9._~-]{16,256}"))
            throw new IllegalArgumentException("请填写链动请求头中的 Merchant-Token");
        JsonNode data = listPage(createClient(token), 1, 0, 0);
        int total = (int) number(data, "total", 0, Integer.MAX_VALUE);
        if (!data.path("list").isArray() || data.path("list").size() != Math.min(PAGE_SIZE, total)) throw invalid();
        if (total > 0) order(data.path("list").get(0));
        settings.save(new AppSetting(CONFIG_KEY, cipher.encryptFor(CONFIG_KEY, token), OffsetDateTime.now()));
    }

    List<Order> list(long start, long end) {
        RestClient active = activeClient();
        var results = new ArrayList<Order>();
        var seen = new HashSet<String>();
        int total = -1;
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        for (int page = 1; page <= MAX_PAGES; page++) {
            if (System.nanoTime() > deadline) throw new Failure("链动订单分页超过时限");
            JsonNode data = listPage(active, page, start, end);
            int reported = (int) number(data, "total", 0, MAX_PAGES * PAGE_SIZE);
            if (total >= 0 && total != reported) throw new Failure("链动订单总数发生变化，将重新同步");
            total = reported;
            JsonNode orders = data.path("list");
            if (!orders.isArray() || orders.size() != Math.min(PAGE_SIZE, total - results.size()))
                throw invalid();
            for (JsonNode item : orders) {
                Order order = order(item);
                if (!seen.add(order.number())) throw new Failure("链动分页出现重复订单，将重新同步");
                results.add(order);
            }
            if (results.size() == total) return results;
        }
        throw invalid();
    }

    private JsonNode listPage(RestClient active, int page, long start, long end) {
        return request(active, "/merchantApi/order/list",
            Map.of("current", page, "pageSize", PAGE_SIZE, "status", 999, "trade_no", "", "contact", "",
                "card_no", "", "start_time", start, "end_time", end));
    }

    Detail detail(String orderNumber, long amountFen) {
        var data = request(activeClient(), "/merchantApi/Order/orderInfo", Map.of("trade_no", orderNumber));
        if (!orderNumber.equals(data.path("trade_no").asText())) throw invalid();
        var cards = data.path("response").path("cards");
        if (!cards.isMissingNode() && !cards.isNull() && (!cards.isArray() || cards.size() > 2000)) throw invalid();
        var fingerprints = new java.util.LinkedHashSet<String>();
        if (cards.isArray()) {
            for (var card : cards) {
                if (!card.isTextual()) throw invalid();
                String code = card.asText().strip();
                if (code.matches("[a-f0-9]{32}")) fingerprints.add(NewApiFinanceClient.digest(code));
            }
        }
        var refund = data.path("refund_amount");
        Long refundFen = refund.isMissingNode() || refund.isNull() || refund.asText().isBlank() ? null : amountFen(refund);
        if (refundFen != null && refundFen > amountFen) throw invalid();
        return new Detail(List.copyOf(fingerprints), refundFen);
    }

    private RestClient activeClient() {
        return settings == null ? client : settings.findById(CONFIG_KEY)
            .map(setting -> createClient(cipher.decryptFor(CONFIG_KEY, setting.getValue()))).orElse(client);
    }

    private JsonNode request(RestClient active, String path, Map<String, ?> parameters) {
        try {
            JsonNode root = active.post().uri(path)
                .accept(MediaType.APPLICATION_JSON).contentType(MediaType.APPLICATION_JSON)
                .body(parameters)
                .retrieve().body(JsonNode.class);
            if (root == null || !root.isObject()) throw invalid();
            if (root.path("code").asInt(-1) != 1)
                throw new Failure("链动未授权此请求，请检查商家会话");
            if (!root.path("data").isObject()) throw invalid();
            return root.path("data");
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403 || status == 429)
                throw new Failure("链动拒绝读取（HTTP " + status + "），请检查登录、权限或真人验证");
            throw new Failure("链动订单接口返回 HTTP " + status);
        } catch (RestClientException e) {
            throw new Failure("链动返回验证页或连接失败，请检查商家会话");
        }
    }

    private Order order(JsonNode item) {
        String id = item.path("trade_no").asText("");
        if (!id.matches("[a-zA-Z0-9_-]{1,100}")) throw invalid();
        int status = (int) number(item, "status", 0, Integer.MAX_VALUE);
        long createdAt = number(item, "create_time", 1, 32_503_680_000L);
        JsonNode paid = item.path("success_time");
        long paidAt = status != 1 && (paid.isMissingNode() || paid.isNull())
            ? 0 : number(item, "success_time", status == 1 ? 1 : 0, 32_503_680_000L);
        return new Order(id, createdAt, paidAt, amountFen(item.path("total_amount")), status);
    }

    private static long amountFen(JsonNode amount) {
        try {
            long value = new BigDecimal(amount.asText()).movePointRight(2).longValueExact();
            if (value >= 0 && value <= 1_000_000_000L) return value;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw invalid();
        }
        throw invalid();
    }

    private static long number(JsonNode node, String field, long min, long max) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()
            || value.longValue() < min || value.longValue() > max) throw invalid();
        return value.longValue();
    }

    private static Failure invalid() { return new Failure("链动订单返回字段或分页结构不完整"); }

    record Order(String number, long createdAt, long paidAt, long amountFen, int status) {}
    record Detail(List<String> fingerprints, Long refundFen) {}

    static final class Failure extends RuntimeException {
        Failure(String message) { super(message); }
    }
}
