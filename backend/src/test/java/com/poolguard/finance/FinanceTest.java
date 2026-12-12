package com.poolguard.finance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.service.OperationLock;
import com.poolguard.service.ProjectConnectionService;
import com.poolguard.service.TokenService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:finance-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
@ActiveProfiles("demo")
@AutoConfigureMockMvc
class FinanceTest {
    @Autowired MockMvc mvc;
    @Autowired TokenService tokens;
    @Autowired ObjectMapper mapper;
    @Autowired FinanceService finance;
    @Autowired OperationLock locks;
    @Autowired JdbcTemplate db;
    @MockitoBean ProjectConnectionService connections;
    @MockitoBean RankingRewardReader rankingRewards;
    @MockitoBean LiandongOrderClient liandong;

    @Test void readsAndMatchesCardsWithoutPersistingSecretsOrTrustingAnIncompleteRead() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var yesterday = LocalDate.now(FinanceService.ZONE).minusDays(1);
        var paidAt = yesterday.atTime(10, 0).atZone(FinanceService.ZONE).toOffsetDateTime();
        long timestamp = paidAt.toEpochSecond() + 3600;
        var unavailable = new AtomicBoolean();
        var nonRead = new AtomicInteger();
        String secret = "NEVER-STORE-THIS-CARD";
        String deliveredCode = "a130d9d08b484d6bb8ba447f34b60d1c";
        server.createContext("/", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) nonRead.incrementAndGet();
            try {
                String path = exchange.getRequestURI().getPath();
                if (unavailable.get() && path.equals("/api/redemption/")) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                List<?> items = switch (path) {
                    case "/api/user/" -> List.of(Map.of("id", 7, "quota", 1000000));
                    case "/api/redemption/" -> List.of(
                        Map.of("id", 42, "used_user_id", 7, "quota", 1000000, "redeemed_time", timestamp, "status", 3, "key", secret),
                        Map.of("id", 43, "used_user_id", 0, "quota", 500000, "redeemed_time", 0, "status", 1, "key", deliveredCode));
                    default -> List.of();
                };
                var data = path.equals("/api/status") ? Map.of("quota_per_unit", 500000)
                    : Map.of("page", 1, "page_size", 100, "total", items.size(), "items", items);
                byte[] response = mapper.writeValueAsString(Map.of("success", true, "data", data))
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var client = new NewApiFinanceClient(mapper, "http://127.0.0.1:" + server.getAddress().getPort(), "test-token", "");
            when(connections.financeClient(anyString(), anyString())).thenReturn(client);
            String auth = "Bearer " + tokens.issue("admin");
            mvc.perform(get("/api/finance")).andExpect(status().isUnauthorized());
            mvc.perform(get("/finance.js")).andExpect(status().isOk());
            try (var lease = locks.acquireFinance()) { finance.collect(client, false, lease); }

            var first = new FinanceService.SaleRow("ORDER-100", paidAt.toString(), 1000L, 0L, 42L, 1_500_000L);
            String fingerprint = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(deliveredCode.getBytes(StandardCharsets.UTF_8)));
            var second = new FinanceService.SaleRow("ORDER-100", paidAt.toString(), 1000L, 0L, null, 500_000L, fingerprint);
            var rows = mapper.writeValueAsBytes(List.of(first, second));
            for (int repeat = 0; repeat < 2; repeat++) {
                mvc.perform(post("/api/finance/sales/import").header("Authorization", auth)
                    .contentType("application/json").content(rows)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.orders").value(1)).andExpect(jsonPath("$.cards").value(2));
            }
            var dashboard = mvc.perform(get("/api/finance").header("Authorization", auth).param("day", yesterday.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sales.paid_fen").value(1000))
                .andExpect(jsonPath("$.sales.net_fen").value(1000))
                .andExpect(jsonPath("$.pendingRisks").value(1))
                .andExpect(jsonPath("$.cards.redeemed").value(1)).andExpect(jsonPath("$.redemptions.unmatched").value(0))
                .andExpect(jsonPath("$.redemptionDetails[0].order_no").value("ORDER-100"))
                .andExpect(jsonPath("$.redemptionDetails[0].wallet_quota").value(1000000))
                .andExpect(jsonPath("$.saleDetails[0].cards").value(2))
                .andExpect(jsonPath("$.unmappedDeliveries").value(0))
                .andExpect(jsonPath("$.quotaPerUnit").value(500000.0))
                .andExpect(jsonPath("$.review.wallet_count").value(1))
                .andExpect(jsonPath("$.issueTotal").value(1)).andExpect(jsonPath("$.issues[0].rule").value("CARD_QUOTA"))
                .andReturn().getResponse().getContentAsString();
            assertThat(dashboard).doesNotContain(secret, deliveredCode, fingerprint);
            mvc.perform(get("/api/finance").header("Authorization", auth).param("day", yesterday.toString())
                .param("onlyUnmatched", "true").param("issues", "audit"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.redemptionDetails").isEmpty())
                .andExpect(jsonPath("$.issues").isEmpty());

            var conflict = new FinanceService.SaleRow("ORDER-CONFLICT", paidAt.toString(), 2000L, 0L, 42L, 1_500_000L);
            mvc.perform(post("/api/finance/sales/import").header("Authorization", auth)
                .contentType("application/json").content(mapper.writeValueAsBytes(List.of(conflict))))
                .andExpect(status().isBadRequest());
            assertThat(db.queryForObject("SELECT COUNT(*) FROM finance_sale WHERE source=?",
                Long.class, client.source())).isEqualTo(1);

            unavailable.set(true);
            try (var lease = locks.acquireFinance()) { finance.collect(client, false, lease); }
            assertThat(db.queryForObject("SELECT COUNT(*) FROM finance_redemption WHERE source=?",
                Long.class, client.source())).isEqualTo(2);
            assertThat(db.queryForObject("SELECT problem FROM finance_sync WHERE source=? AND dataset='REDEMPTIONS'",
                String.class, client.source())).contains("403");
            assertThat(nonRead).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test void scheduledCollectionBooksPaidOrdersAndMatchesDeliveredCards() throws Exception {
        var day = LocalDate.now(FinanceService.ZONE).minusDays(1);
        long paidAt = day.atTime(10, 0).atZone(FinanceService.ZONE).toEpochSecond();
        String source = "liandong-test";
        String fingerprint = NewApiFinanceClient.digest("0123456789abcdef0123456789abcdef");
        var client = mock(NewApiFinanceClient.class);
        when(connections.financeClient(anyString(), anyString())).thenReturn(client);
        when(client.source()).thenReturn(source);
        when(client.enabled()).thenReturn(true);
        when(client.redemptions()).thenReturn(List.of(new NewApiFinanceClient.Redemption(900, 7, 500_000, paidAt + 40, 3, fingerprint)));
        when(liandong.configured()).thenReturn(true);
        when(liandong.list(anyLong(), anyLong())).thenReturn(List.of(
            new LiandongOrderClient.Order("LD-PAID", paidAt - 12, paidAt, 1200, 1),
            new LiandongOrderClient.Order("LD-DETAIL-PENDING", paidAt - 30, paidAt, 300, 1),
            new LiandongOrderClient.Order("LD-UNPAID", paidAt - 8, 0, 3000, 0)));
        when(liandong.detail("LD-PAID", 1200)).thenReturn(new LiandongOrderClient.Detail(List.of(fingerprint), 200L));
        when(liandong.detail("LD-DETAIL-PENDING", 300)).thenReturn(new LiandongOrderClient.Detail(List.of(), null));
        for (int repeat = 0; repeat < 2; repeat++) {
            try (var lease = locks.acquireFinance()) { finance.collect(client, repeat > 0, lease); }
        }
        String auth = "Bearer " + tokens.issue("admin");
        mvc.perform(get("/api/finance").header("Authorization", auth).param("day", day.toString()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.sales.orders").value(2))
            .andExpect(jsonPath("$.sales.paid_fen").value(1500))
            .andExpect(jsonPath("$.sales.refund_fen").value(200))
            .andExpect(jsonPath("$.sales.known_refunds").value(1))
            .andExpect(jsonPath("$.sales.net_fen").doesNotExist())
            .andExpect(jsonPath("$.redemptions.unmatched").value(0))
            .andExpect(jsonPath("$.redemptionDetails[0].order_no").value("LD-PAID"))
            .andExpect(jsonPath("$.issues[0].rule").value("REFUNDED_CARD"));

        when(liandong.list(anyLong(), anyLong())).thenThrow(new LiandongOrderClient.Failure("链动要求验证"));
        try (var lease = locks.acquireFinance()) { finance.collect(client, true, lease); }
        mvc.perform(get("/api/finance").header("Authorization", auth).param("day", day.toString()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.liandongState.problem").value("链动要求验证"))
            .andExpect(jsonPath("$.sales.orders").value(2))
            .andExpect(jsonPath("$.redemptionDetails[0].order_no").value("LD-PAID"));
    }

    @Test void reconcilesActualRewardsAndChecksOnlyComparableWallets() throws Exception {
        var day = LocalDate.now(FinanceService.ZONE).minusDays(1);
        long now = Instant.now().getEpochSecond();
        String source = "ranking-test";
        var client = mock(NewApiFinanceClient.class);
        when(connections.financeClient(anyString(), anyString())).thenReturn(client);
        when(client.source()).thenReturn(source);
        when(client.enabled()).thenReturn(true);
        when(rankingRewards.configuredFor(source)).thenReturn(true);

        var before = List.of(new RankingRewardReader.Reward(day, 375, 3, 500_000, now - 500),
            new RankingRewardReader.Reward(day, 48, 2, 1_000_000, now - 500),
            new RankingRewardReader.Reward(day, 501, 1, 2_000_000, now - 100));
        var after = new java.util.ArrayList<>(before);
        after.add(new RankingRewardReader.Reward(day.plusDays(1), 502, 1, 2_000_000, now));
        when(rankingRewards.read()).thenReturn(before, after);
        when(client.wallets()).thenReturn(List.of(new NewApiFinanceClient.Wallet(375, 600_000),
            new NewApiFinanceClient.Wallet(48, 1_073_994), new NewApiFinanceClient.Wallet(501, 2_700_000),
            new NewApiFinanceClient.Wallet(502, 2_700_000)));

        String snapshot = """
            INSERT INTO finance_wallet(source,user_id,quota,observed_at,ranking_quota,prior_quota,prior_at,prior_ranking_quota)
            VALUES (?,?,?,?,?,?,?,?)
            """;
        db.update(snapshot, source, 375, 600_000, now - 300, 500_000, 100_000, now - 600, 0);
        db.update(snapshot, source, 48, 1_076_322, now - 300, 1_000_000, 100_000, now - 600, 0);
        db.update(snapshot, source, 501, 700_000, now - 300, 0, 100_000, now - 600, 0);
        db.update(snapshot, source, 502, 700_000, now - 300, 0, 100_000, now - 600, 0);

        try (var lease = locks.acquireFinance()) { finance.collect(client, false, lease); }
        assertThat(db.queryForList("SELECT user_id FROM finance_issue WHERE source=? AND rule='BALANCE_INCREASE'",
            Long.class, source)).containsExactly(501L);
        assertThat(db.queryForObject("SELECT evidence FROM finance_issue WHERE source=? AND user_id=501",
            String.class, source)).contains("600000", "已扣除实际排行榜奖励");
        assertThat(db.queryForObject("SELECT ranking_quota FROM finance_wallet WHERE source=? AND user_id=502",
            Long.class, source)).isNull();

        String auth = "Bearer " + tokens.issue("admin");
        mvc.perform(get("/api/finance").header("Authorization", auth).param("day", day.toString()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.rankingRewardsConfigured").value(true))
            .andExpect(jsonPath("$.rankingRewards.users").value(3))
            .andExpect(jsonPath("$.rankingRewards.quota").value(3_500_000))
            .andExpect(jsonPath("$.rankingRewardDetails[1].user_id").value(48))
            .andExpect(jsonPath("$.rankingRewardDetails[1].awarded_quota").value(1_000_000))
            .andExpect(jsonPath("$.rankingRewardDetails[2].awarded_at").value(now - 500));
    }
}
