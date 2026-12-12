package com.poolguard.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class LiandongOrderClientTest {
    private static final String ORDERS = "https://wzyp.cn/merchantApi/order/list";

    @Test
    void readsCompletePaginationAndKeepsCurrencyInCents() throws Exception {
        var builder = RestClient.builder().baseUrl("https://wzyp.cn");
        var upstream = MockRestServiceServer.bindTo(builder).build();
        var merchant = new LiandongOrderClient(builder.build(), true);
        var mapper = new ObjectMapper();
        var first = new ArrayList<Map<String, Object>>();
        for (int n = 1; n <= 20; n++) {
            first.add(Map.of("trade_no", "TEST-" + n, "create_time", 1795182000, "success_time", 1795182010,
                "status", 1, "total_amount", "5.01"));
        }
        var last = Map.of("trade_no", "TEST-21", "create_time", 1795182000, "status", 0, "total_amount", "5.01");
        upstream.expect(requestTo(ORDERS)).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("{\"current\":1,\"pageSize\":20,\"status\":999}"))
            .andRespond(withSuccess(mapper.writeValueAsString(Map.of("code", 1, "data", Map.of("total", 21, "list", first))), MediaType.APPLICATION_JSON));
        upstream.expect(requestTo(ORDERS)).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("{\"current\":2}"))
            .andRespond(withSuccess(mapper.writeValueAsString(Map.of("code", 1, "data", Map.of("total", 21, "list", java.util.List.of(last)))), MediaType.APPLICATION_JSON));
        var orders = merchant.list(1795000000, 1795200000);
        assertThat(orders).hasSize(21);
        assertThat(orders.get(0).amountFen()).isEqualTo(501);
        assertThat(orders.get(20).paidAt()).isZero();
        upstream.verify();
    }

    @Test
    void permissionChallengeCannotBeReportedAsAnEmptySuccessfulSync() {
        var builder = RestClient.builder().baseUrl("https://wzyp.cn");
        var upstream = MockRestServiceServer.bindTo(builder).build();
        var merchant = new LiandongOrderClient(builder.build(), true);
        upstream.expect(requestTo(ORDERS)).andRespond(withStatus(HttpStatus.FORBIDDEN).body("<html>verify</html>"));
        assertThatThrownBy(() -> merchant.list(1, 2)).isInstanceOf(LiandongOrderClient.Failure.class)
            .hasMessageContaining("403");
        upstream.verify();
    }

    @Test
    void readsDeliveryFingerprintsAndLeavesMissingRefundUnknown() {
        var builder = RestClient.builder().baseUrl("https://wzyp.cn");
        var upstream = MockRestServiceServer.bindTo(builder).build();
        var merchant = new LiandongOrderClient(builder.build(), true);
        upstream.expect(requestTo("https://wzyp.cn/merchantApi/Order/orderInfo")).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("{\"trade_no\":\"LD-TEST\"}"))
            .andRespond(withSuccess("""
                {"code":1,"data":{"trade_no":"LD-TEST","response":{"cards":["0123456789abcdef0123456789abcdef"]}}}
                """, MediaType.APPLICATION_JSON));
        var detail = merchant.detail("LD-TEST", 1200);
        assertThat(detail.fingerprints()).containsExactly(NewApiFinanceClient.digest("0123456789abcdef0123456789abcdef"));
        assertThat(detail.refundFen()).isNull();
        upstream.verify();
    }
}
