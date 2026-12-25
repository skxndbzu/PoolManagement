package com.poolguard.finance;

import com.poolguard.alert.AlertService;
import com.poolguard.service.OperationLock;
import com.poolguard.service.ProjectConnectionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Service
public class FinanceService {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int LIANDONG_LOOKBACK_DAYS = 14;
    private static final long CREDIT_GRACE_SECONDS = 600;
    private static final long MAX_SNAPSHOT_GAP = 1800;
    private static final long MAX_AMOUNT_FEN = 1_000_000_000L;
    private static final long MAX_ID = 9_007_199_254_740_991L;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ProjectConnectionService connection;
    private final LiandongOrderClient liandong;
    private final RankingRewardReader rankingRewards;
    private final UsageLogReader usageLogs;
    private final ObjectMapper mapper;
    private final String upstreamFile;
    private final String upstreamSource;
    private final OperationLock locks;
    private final AlertService alerts;
    private final boolean automatic;
    private final boolean demo;
    private final String dedicatedToken;
    private final String adminUserId;
    private final long alertQuota;
    private final AtomicBoolean running = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "finance-collector");
        thread.setDaemon(true);
        return thread;
    });

    public FinanceService(JdbcTemplate db, PlatformTransactionManager manager, ProjectConnectionService connection,
                          LiandongOrderClient liandong, RankingRewardReader rankingRewards, UsageLogReader usageLogs,
                          ObjectMapper mapper, @Value("${poolguard.finance.upstreams.file:}") String upstreamFile,
                          @Value("${poolguard.finance.upstreams.source:}") String upstreamSource,
                          OperationLock locks, AlertService alerts, @Value("${poolguard.demo:false}") boolean demo,
                          @Value("${poolguard.finance.enabled:true}") boolean automatic,
                          @Value("${poolguard.finance.token:}") String dedicatedToken,
                          @Value("${poolguard.finance.admin-user-id:}") String adminUserId,
                          @Value("${poolguard.finance.balance-alert-quota:1}") long alertQuota) {
        this.db = new JdbcTemplate(Objects.requireNonNull(db.getDataSource())) {
            @Override protected RowMapper<Map<String, Object>> getColumnMapRowMapper() {
                return new ColumnMapRowMapper() {
                    @Override protected String getColumnKey(String name) {
                        return name.toLowerCase(Locale.ROOT);
                    }
                };
            }
        };
        this.tx = new TransactionTemplate(manager);
        this.connection = connection;
        this.liandong = liandong;
        this.rankingRewards = rankingRewards;
        this.usageLogs = usageLogs;
        this.mapper = mapper;
        this.upstreamFile = upstreamFile;
        this.upstreamSource = upstreamSource;
        this.locks = locks;
        this.alerts = alerts;
        this.demo = demo;
        this.automatic = automatic && !demo;
        this.dedicatedToken = dedicatedToken;
        this.adminUserId = adminUserId;
        this.alertQuota = Math.max(1, alertQuota);
    }

    @PostConstruct
    void demoSchema() {
        if (!demo) return;
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_BROWSER_STATEMENT'", Long.class)==0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V27__finance_browser_statement.sql")).execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_CHANNEL_POLICY'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V26__channel_purchase_policy.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_UPSTREAM_OBSERVATION'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V25__upstream_observations.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_DAILY_RATE'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V24__finance_daily_rates.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_USAGE_DETAIL'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V23__finance_usage_detail.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        // The existing demo schema is managed by Hibernate. Initialize only the JDBC tables here.
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_SYNC'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V16__financial_monitoring.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_REVIEW'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V17__daily_finance_review.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_LIANDONG_ORDER'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V18__liandong_orders.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='FINANCE_RANKING_REWARD'", Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__ranking_rewards.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        if (db.queryForObject("""
            SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
            WHERE TABLE_NAME='FINANCE_LIANDONG_ORDER' AND COLUMN_NAME='DETAIL_CHECKED_AT'
            """, Long.class) == 0)
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V20__liandong_finance_reconciliation.sql"))
                .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V30__liandong_fee.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V31__finance_excluded_channels.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V32__finance_balance_alerts.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V33__finance_balance_alert_timing.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V29__channel_recharge_ratio.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V28__finance_wallet_username.sql"))
            .execute(Objects.requireNonNull(db.getDataSource()));
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    private NewApiFinanceClient client() { return connection.financeClient(dedicatedToken, adminUserId); }

    @Scheduled(initialDelayString = "${poolguard.finance.initial-delay-ms:15000}",
        fixedDelayString = "${poolguard.finance.poll-ms:300000}")
    public void scheduled() {
        if (automatic) start(false);
    }

    public boolean start(boolean manual) {
        if (demo) return false;
        if (!running.compareAndSet(false, true)) return false;
        worker.execute(() -> {
            try (var lease = locks.acquireFinance()) {
                collect(client(), manual, lease);
            } catch (ResponseStatusException e) {
                if (e.getStatusCode() != HttpStatus.CONFLICT)
                    LoggerFactory.getLogger(FinanceService.class).warn("财务采集暂不可用，HTTP {}", e.getStatusCode().value());
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(FinanceService.class).warn("财务采集未完成，{}", e.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    public void connectLiandong(String token) {
        if (demo) throw new ResponseStatusException(HttpStatus.CONFLICT, "演示环境不可连接链动");
        try (var lease = locks.acquireFinance()) {
            lease.assertHeld();
            liandong.verifyAndSave(token);
        } catch (LiandongOrderClient.Failure e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
        start(true);
    }

    void collect(NewApiFinanceClient api, boolean manual, OperationLock.Lease lease) {
        String source = api.source();
        long at = Instant.now().getEpochSecond();
        if (!upstreamFile.isBlank() && upstreamSource.equals(source)) {
            try {
                var samples = mapper.readTree(Files.readString(Path.of(upstreamFile)));
                if (!samples.isArray() || samples.isEmpty()) throw new java.io.IOException();
                lease.assertHeld();
                tx.executeWithoutResult(ignored -> {
                    for (JsonNode sample : samples) saveUpstream(source, sample);
                    status(source, "UPSTREAM", at, at - samples.get(0).path("checked_at").asLong() > 1800
                        ? "上游财务采集已超过 30 分钟" : null);
                });
            } catch (java.io.IOException e) {
                status(source, "UPSTREAM", at, "上游快照暂不可读");
            }
        }
        syncLiandong(source, at, manual, lease);
        boolean trackRewards = rankingRewards.configuredFor(source);
        if (!api.enabled() && !trackRewards) return;
        if (!api.enabled()) {
            var rewards = read(rankingRewards::read);
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> syncRankingRewards(source, rewards, at));
            return;
        }
        var redemptions = read(api::redemptions);
        var topups = read(api::paidTopUps);
        var beforeRewards = trackRewards ? read(rankingRewards::read) : new Read<RankingRewardReader.Reward>(List.of(), null);
        var wallets = read(api::wallets);
        long observedAt = Instant.now().getEpochSecond();
        var walletUsage = read(() -> usageLogs.usage(api, observedAt - MAX_SNAPSHOT_GAP, observedAt - 1));
        var rewards = trackRewards ? read(rankingRewards::read) : beforeRewards;
        var audit = read(() -> api.audit(at - 86_400, at - 1));
        BigDecimal quotaPerUnit;
        try {
            quotaPerUnit = api.quotaPerUnit();
        } catch (NewApiFinanceClient.ReadFailure e) {
            quotaPerUnit = null;
        }
        lease.assertHeld();
        tx.executeWithoutResult(ignored -> {
            status(source, "REDEMPTIONS", at, redemptions.problem());
            status(source, "TOPUPS", at, topups.problem());
            status(source, "WALLETS", observedAt, wallets.problem());
            status(source, "AUDIT", at, audit.problem());
            if (redemptions.ok()) {
                saveRedemptions(source, redemptions.items());
                matchDeliveredCards(source, at);
                checkCards(source, at);
            }
            if (trackRewards) syncRankingRewards(source, rewards, observedAt);
            if (wallets.ok()) {
                saveWallets(source, wallets.items(), redemptions, topups, trackRewards,
                    stableRewardTotals(beforeRewards, rewards), walletUsage.items(), observedAt);
            }
            if (audit.ok()) {
                for (var event : audit.items()) {
                    boolean credit = event.manualCredit();
                    String balances = event.before() == null || event.after() == null ? "" :
                        "，余额由 " + event.before() + " 调整为 " + event.after() + " quota";
                    issue(source, "audit:" + event.key(), credit ? "MANUAL_CREDIT" : "ADMIN_OPERATION",
                        credit ? "REVIEW" : "INFO", event.userId(), "管理员 #" + event.actor() + " 执行 " +
                        event.action() + balances + "，时间 " + Instant.ofEpochSecond(event.at()).atZone(ZONE)
                            .toOffsetDateTime(), event.at(), credit);
                }
            }
        });

        refreshUsage(api, at, manual, lease);
        lease.assertHeld();
        LocalDate today = Instant.ofEpochSecond(at).atZone(ZONE).toLocalDate();
        BigDecimal currentRatio = quotaPerUnit;
        tx.executeWithoutResult(ignored -> {
            saveReview(source, today, at, wallets, redemptions.ok(), topups.ok(), currentRatio);
            // Also refresh yesterday with the latest order and redemption evidence.
            saveReview(source, today.minusDays(1), at, wallets, redemptions.ok(), topups.ok(), currentRatio);
        });
    }

    private void syncRankingRewards(String source, Read<RankingRewardReader.Reward> rewards, long at) {
        status(source, "RANKING_REWARDS", at, rewards.problem());
        if (!rewards.ok()) return;
        var stored = new HashSet<>(db.query("""
            SELECT ranking_date,user_id FROM finance_ranking_reward WHERE source=?
            """, (rs, row) -> new RewardKey(rs.getObject(1, LocalDate.class), rs.getLong(2)), source));
        // Each settlement and its credited amounts are immutable in New API.
        var added = rewards.items().stream().filter(reward -> stored.add(new RewardKey(reward.day(), reward.userId()))).toList();
        db.batchUpdate("""
            INSERT INTO finance_ranking_reward(source,ranking_date,user_id,position,awarded_quota,awarded_at)
            VALUES (?,?,?,?,?,?)
            """, added, 100, (ps, reward) -> {
                ps.setString(1, source); ps.setObject(2, reward.day()); ps.setLong(3, reward.userId());
                ps.setInt(4, reward.position()); ps.setLong(5, reward.quota()); ps.setLong(6, reward.awardedAt());
            });
    }

    private void syncLiandong(String source, long at, boolean manual, OperationLock.Lease lease) {
        if (!liandong.configured()) return;
        Long latest = db.queryForObject("""
            SELECT MAX(checked_at) FROM finance_sync WHERE source=? AND dataset='LIANDONG_ORDERS'
            """, Long.class, source);
        if (!manual && latest != null && at - latest < 900) return;
        long start = Instant.ofEpochSecond(at).atZone(ZONE).toLocalDate().minusDays(LIANDONG_LOOKBACK_DAYS)
            .atStartOfDay(ZONE).toEpochSecond();
        var orders = read(() -> liandong.list(start, at));
        lease.assertHeld();
        tx.executeWithoutResult(ignored -> {
            status(source, "LIANDONG_ORDERS", at, orders.problem());
            if (!orders.ok()) return;
            saveLiandongOrders(source,orders.items(),at);
        });
        if (orders.ok()) syncLiandongDetails(source, at, lease);
    }

    private void saveLiandongOrders(String source, List<LiandongOrderClient.Order> orders, long at) {
        var saved = new HashSet<>(db.queryForList("SELECT order_no FROM finance_liandong_order WHERE source=?",
            String.class, source));
        var existing = orders.stream().filter(order -> saved.contains(order.number())).toList();
        db.batchUpdate("""
            UPDATE finance_liandong_order SET created_at=?,paid_at=?,amount_fen=?,upstream_status=?,checked_at=?
            WHERE source=? AND order_no=?
            """, existing, 100, (ps, order) -> {
                ps.setLong(1, order.createdAt()); ps.setLong(2, order.paidAt()); ps.setLong(3, order.amountFen());
                ps.setInt(4, order.status()); ps.setLong(5, at); ps.setString(6, source); ps.setString(7, order.number());
            });
        var added = orders.stream().filter(order -> !saved.contains(order.number())).toList();
        db.batchUpdate("""
            INSERT INTO finance_liandong_order(source,order_no,created_at,paid_at,amount_fen,upstream_status,checked_at)
            VALUES (?,?,?,?,?,?,?)
            """, added, 100, (ps, order) -> {
            ps.setString(1, source); ps.setString(2, order.number()); ps.setLong(3, order.createdAt());
            ps.setLong(4, order.paidAt()); ps.setLong(5, order.amountFen()); ps.setInt(6, order.status()); ps.setLong(7, at);
        });
        for (var order : orders) {
            if (order.status() != 1) continue;
            var savedSale = storedSale(source, order.number());
            if (savedSale.isEmpty()) {
                db.update("INSERT INTO finance_sale VALUES (?,?,?,?,NULL)",
                    source, order.number(), order.paidAt(), order.amountFen());
            } else {
                var previous = savedSale.get(0);
                if (previous.paidAt() != order.paidAt() || previous.paid() != order.amountFen())
                    issue(source, "liandong-sale:" + order.number(), "ORDER_SOURCE_CONFLICT", "REVIEW", null,
                        "链动订单 " + order.number() + " 的付款时间或金额与已入账记录不一致。", at, true);
            }
        }
    }

    public record BrowserOrder(String number, long createdAt, long paidAt, long amountFen, int status,
                               Long refundFen, List<String> fingerprints) {}
    public record BrowserStatement(LocalDate day, Integer total, List<BrowserOrder> orders) {}

    public int importBrowserStatement(BrowserStatement statement) {
        if (statement.day()==null || statement.day().isAfter(LocalDate.now(ZONE)) || statement.day().getYear()<2000 ||
            statement.orders()==null || statement.total()==null || statement.total()!=statement.orders().size() ||
            statement.total()>2000) throw new IllegalArgumentException("账日或分页总数无效");
        long start=statement.day().atStartOfDay(ZONE).toEpochSecond();
        var ids=new HashSet<String>();
        var orders=new java.util.ArrayList<LiandongOrderClient.Order>();
        for (var o:statement.orders()) {
            if (o==null || o.number()==null || !o.number().matches("[a-zA-Z0-9_-]{1,100}") || !ids.add(o.number())
                || o.createdAt()<start || o.createdAt()>=start+86400 || o.status()<0 || o.paidAt()<0
                || (o.status()==1 && o.paidAt()<o.createdAt()) || o.amountFen()<0 || o.amountFen()>MAX_AMOUNT_FEN
                || (o.refundFen()!=null && (o.refundFen()<0 || o.refundFen()>o.amountFen())) ||
                o.fingerprints()==null || o.fingerprints().size()>2000 ||
                o.fingerprints().stream().anyMatch(f -> f==null || !f.matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("订单数据或账日不匹配");
            orders.add(new LiandongOrderClient.Order(o.number(),o.createdAt(),o.paidAt(),o.amountFen(),o.status()));
        }
        String source=client().source();
        long at=Instant.now().getEpochSecond();
        try(var lease=locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                saveLiandongOrders(source,orders,at);
                for(var o:statement.orders()) if(o.status()==1) {
                    var sale=storedSale(source,o.number()).get(0);
                    if(sale.paid()==o.amountFen() && sale.paidAt()==o.paidAt())
                        saveLiandongDetail(source,o.number(),new LiandongOrderClient.Detail(o.fingerprints(),o.refundFen()),at);
                }
                matchDeliveredCards(source,at);
                checkCards(source,at);
                db.update("DELETE FROM finance_browser_statement WHERE source=? AND order_day=?",source,statement.day());
                db.update("INSERT INTO finance_browser_statement VALUES (?,?,?,?)",source,statement.day(),at,orders.size());
            });
        }
        return orders.size();
    }

    private void syncLiandongDetails(String source, long at, OperationLock.Lease lease) {
        var due = db.query("""
            SELECT o.order_no, s.paid_fen FROM finance_liandong_order o
            JOIN finance_sale s ON o.source=s.source AND o.order_no=s.order_no
                AND o.paid_at=s.paid_at AND o.amount_fen=s.paid_fen
            WHERE o.source=? AND o.checked_at=? AND (o.detail_checked_at IS NULL OR o.detail_checked_at<=?)
            ORDER BY COALESCE(o.detail_checked_at,0), o.paid_at DESC, o.order_no LIMIT 20
            """, (rs, row) -> new DetailRequest(rs.getString(1), rs.getLong(2)), source, at, at - 3600);
        if (due.isEmpty()) return;
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(25).toNanos();
        String problem = null;
        for (var order : due) {
            if (System.nanoTime() >= deadline) break;
            try {
                var detail = liandong.detail(order.number(), order.paidFen());
                lease.assertHeld();
                tx.executeWithoutResult(ignored -> saveLiandongDetail(source, order.number(), detail, at));
            } catch (LiandongOrderClient.Failure e) {
                problem = e.getMessage();
                lease.assertHeld();
                db.update("UPDATE finance_liandong_order SET detail_checked_at=? WHERE source=? AND order_no=?",
                    at, source, order.number());
                break;
            }
        }
        lease.assertHeld();
        status(source, "LIANDONG_DETAILS", at, problem);
    }

    private void saveLiandongDetail(String source, String order, LiandongOrderClient.Detail detail, long at) {
        Long refunded = detail.refundFen();
        if (refunded != null) db.update("""
            UPDATE finance_sale SET refund_fen=? WHERE source=? AND order_no=? AND (refund_fen IS NULL OR refund_fen<?)
            """, refunded, source, order, refunded);
        for (String fingerprint : detail.fingerprints()) {
            var existing = storedDelivery(source, fingerprint);
            if (existing.isEmpty() || existing.get(0).order().equals(order)) {
                saveDelivery(source, fingerprint, new Card(order, 0));
            } else {
                issue(source, "liandong-delivery:" + fingerprint, "LIANDONG_DELIVERY_CONFLICT", "HIGH", null,
                    "链动订单 " + order + " 与订单 " + existing.get(0).order() + " 返回了同一张发货卡。", at, true);
            }
        }
        db.update("UPDATE finance_liandong_order SET detail_checked_at=? WHERE source=? AND order_no=?", at, source, order);
    }

    private void saveReview(String source, LocalDate day, long at, Read<NewApiFinanceClient.Wallet> wallets,
                            boolean redemptionsReady, boolean topupsReady, BigDecimal quotaPerUnit) {
        Long walletCount = wallets.ok() ? (long) wallets.items().size() : null;
        int updated = db.update("""
            UPDATE finance_review SET checked_at=?, wallet_count=?, redemptions_ready=?, topups_ready=?,
                quota_per_unit=COALESCE(?, quota_per_unit)
            WHERE source=? AND review_date=?
            """, at, walletCount, redemptionsReady, topupsReady, quotaPerUnit, source, day);
        if (updated == 0) db.update("INSERT INTO finance_review VALUES (?,?,?,?,?,?,?)",
            source, day, at, walletCount, redemptionsReady, topupsReady, quotaPerUnit);
    }

    private void refreshUsage(NewApiFinanceClient api, long at, boolean manual, OperationLock.Lease lease) {
        String source = api.source();
        ZonedDateTime now = Instant.ofEpochSecond(at).atZone(ZONE);
        LocalDate today = now.toLocalDate();
        // Reopen recent dates once daily so logs written late still reach historical reports.
        for (int age = 1; age <= 7; age++) {
            if (age == 1 && now.toLocalTime().isBefore(LocalTime.of(0, 30))) continue;
            LocalDate day = today.minusDays(age);
            var existing = db.query("SELECT checked_at, problem FROM finance_report WHERE source=? AND report_date=?",
                (rs, row) -> new SyncStamp(rs.getLong(1), rs.getString(2)), source, day);
            if (!manual && !existing.isEmpty()) {
                SyncStamp prior = existing.get(0);
                long next = prior.problem() == null
                    ? today.atTime(2, 0).atZone(ZONE).toEpochSecond() : prior.at() + 1800;
                if ((prior.at() >= next && prior.problem() == null) || at < next) continue;
            }
            long from = day.atStartOfDay(ZONE).toEpochSecond();
            long end = day.plusDays(1).atStartOfDay(ZONE).toEpochSecond() - 1;
            var usage = read(() -> usageLogs.usage(api, from, end));
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                saveReport(source, day, at, usage);
                if (day.equals(today.minusDays(1))) status(source, "USAGE", at, usage.problem());
            });
            // One historical date per run, in addition to the current day. Backfill is deliberately paced.
            break;
        }
        long start = today.atStartOfDay(ZONE).toEpochSecond();
        long end = at - 30;
        if (end < start) return;
        var recent = read(() -> usageLogs.usage(api, Math.max(start, end - 900), end));
        lease.assertHeld();
        tx.executeWithoutResult(ignored -> {
            status(source, "RECENT_USAGE", at, recent.problem());
            if (recent.ok()) checkRecentUsage(source, recent.items(), at);
        });
        if (!recent.ok()) return;
        var daily = end - start <= 900 ? recent : read(() -> usageLogs.usage(api, start, end));
        lease.assertHeld();
        tx.executeWithoutResult(ignored -> saveReport(source, today, at, daily));
    }

    private void saveReport(String source, LocalDate day, long at, Read<NewApiFinanceClient.Usage> usage) {
        long wallet = 0, subscription = 0, unknown = 0;
        for (var event : usage.items()) {
            if (event.probe()) continue;
            if ("wallet".equals(event.billing())) wallet = Math.addExact(wallet, event.quota());
            else if ("subscription".equals(event.billing())) subscription = Math.addExact(subscription, event.quota());
            else unknown = Math.addExact(unknown, event.quota());
        }
        if (!usage.ok() && db.update("UPDATE finance_report SET problem=? WHERE source=? AND report_date=? AND consumption_count IS NOT NULL",
            usage.problem(), source, day) > 0) return;
        db.update("DELETE FROM finance_usage_detail WHERE source=? AND report_date=?", source, day);
        db.batchUpdate("""
            INSERT INTO finance_usage_detail(source,report_date,event_key,user_id,channel_id,model,is_probe,quota,tokens)
            VALUES (?,?,?,?,?,?,?,?,?)
            """, usage.items(), 500, (ps, event) -> {
                ps.setString(1, source); ps.setObject(2, day); ps.setString(3, event.key()); ps.setLong(4, event.userId());
                ps.setLong(5, event.channel()); ps.setString(6, event.model()); ps.setBoolean(7, event.probe());
                ps.setLong(8, event.quota()); ps.setLong(9, event.tokens());
            });
        db.update("DELETE FROM finance_report WHERE source=? AND report_date=?", source, day);
        db.update("INSERT INTO finance_report VALUES (?,?,?,?,?,?,?,?)", source, day, at,
            usage.ok() ? (long) usage.items().size() : null, usage.ok() ? wallet : null,
            usage.ok() ? subscription : null, usage.ok() ? unknown : null, usage.problem());
    }

    private void checkRecentUsage(String source, List<NewApiFinanceClient.Usage> entries, long at) {
        Map<Long, Long> uncharged = new HashMap<>();
        for (var event : entries) {
            if (event.probe()) continue;
            if ("wallet".equals(event.billing()) && event.quota() == 0 && event.tokens() >= 100)
                uncharged.merge(event.userId(), 1L, Long::sum);
        }
        uncharged.forEach((user, count) -> {
            if (count >= 10) issue(source, "zero:" + user, "ZERO_QUOTA", "REVIEW", user,
                "最近 15 分钟内有 " + count + " 次产生至少 100 tokens 的钱包调用记录为零扣费，请核对模型定价及结算。",
                at, true);
        });
        resolve(source, "ZERO_QUOTA", at - 900, at);
    }

    private void saveRedemptions(String source, List<NewApiFinanceClient.Redemption> redemptions) {
        db.batchUpdate("""
            UPDATE finance_redemption SET user_id=?,quota=?,redeemed_at=?,code_fingerprint=COALESCE(?,code_fingerprint)
            WHERE source=? AND redemption_id=? AND (redeemed_at=0 OR ?>0)
            """, redemptions, 200, (ps, item) -> {
            ps.setLong(1, item.userId()); ps.setLong(2, item.quota()); ps.setLong(3, item.at());
            ps.setString(4, item.fingerprint()); ps.setString(5, source); ps.setLong(6, item.id()); ps.setLong(7, item.at());
        });
        var known = new HashSet<>(db.queryForList("SELECT redemption_id FROM finance_redemption WHERE source=?", Long.class, source));
        db.batchUpdate("INSERT INTO finance_redemption(source,redemption_id,user_id,quota,redeemed_at,code_fingerprint) VALUES (?,?,?,?,?,?)",
            redemptions.stream().filter(item -> !known.contains(item.id())).toList(), 200, (ps, item) -> {
                ps.setString(1, source); ps.setLong(2, item.id()); ps.setLong(3, item.userId());
                ps.setLong(4, item.quota()); ps.setLong(5, item.at());
                ps.setString(6, item.fingerprint());
            });
        // Preserve redeemed history when New API hides invalid/deleted codes, while keeping missing inventory visible.
        var visible = new HashSet<Long>();
        redemptions.forEach(item -> visible.add(item.id()));
        if (!known.isEmpty()) {
            var missing = known.stream().filter(id -> !visible.contains(id)).toList();
            db.batchUpdate("DELETE FROM finance_redemption WHERE source=? AND redemption_id=? AND redeemed_at=0",
                missing, 200, (ps, id) -> { ps.setString(1, source); ps.setLong(2, id); });
        }
    }

    private void matchDeliveredCards(String source, long at) {
        var matches = db.query("""
            SELECT d.order_no, d.expected_quota, MIN(r.redemption_id) AS id, COUNT(*) AS candidates
            FROM finance_delivered_card d JOIN finance_redemption r ON d.source=r.source AND d.code_fingerprint=r.code_fingerprint
            WHERE d.source=?
            GROUP BY d.code_fingerprint,d.order_no,d.expected_quota
            """, (rs, n) -> new DeliveryMatch(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), source);
        for (var match : matches) {
            var saved = storedCard(source, match.id());
            if (match.candidates() != 1 || (!saved.isEmpty() && !saved.get(0).order().equals(match.order()))) {
                issue(source, "binding:" + match.id(), "CARD_BINDING_CONFLICT", "HIGH", null,
                    "链动订单 " + match.order() + " 的发货记录与兑换码 #" + match.id() + " 的现有绑定冲突。", at, true);
                continue;
            }
            if (saved.isEmpty()) saveCard(source, match.id(), new Card(match.order(), match.expected()));
            else if (saved.get(0).expected() == 0 && match.expected() > 0) {
                db.update("UPDATE finance_card SET expected_quota=? WHERE source=? AND redemption_id=?",
                    match.expected(), source, match.id());
            } else if (match.expected() > 0 && match.expected() != saved.get(0).expected()) {
                issue(source, "binding:" + match.id(), "CARD_BINDING_CONFLICT", "HIGH", null,
                    "链动订单 " + match.order() + " 的发货面额与兑换码 #" + match.id() + " 的现有绑定不一致。", at, true);
            }
        }
        resolve(source, "CARD_BINDING_CONFLICT", at, at);
    }

    private void saveWallets(String source, List<NewApiFinanceClient.Wallet> wallets,
                             Read<NewApiFinanceClient.Redemption> redemptions, Read<NewApiFinanceClient.TopUp> topups,
                             boolean trackRewards, Map<Long, Long> stableRewards, List<NewApiFinanceClient.Usage> usage, long at) {
        var previous = new HashMap<Long, WalletStamp>();
        db.query("""
            SELECT user_id,quota,observed_at,ranking_quota,prior_quota,prior_at,prior_ranking_quota
            FROM finance_wallet WHERE source=?
            """,
            rs -> {
                previous.put(rs.getLong(1), new WalletStamp(rs.getLong(2), rs.getLong(3),
                    rs.getObject(4, Long.class), rs.getObject(5, Long.class), rs.getObject(6, Long.class),
                    rs.getObject(7, Long.class)));
            }, source);
        var creditTimes = new HashMap<Long, Long>();
        redemptions.items().stream().filter(card -> card.status() == 3 && card.userId() > 0 && card.at() > 0)
            .forEach(card -> creditTimes.merge(card.userId(), card.at(), Math::max));
        topups.items().forEach(payment -> creditTimes.merge(payment.userId(),
            payment.at() > 0 ? payment.at() : at, Math::max));
        var debits = new HashMap<Long, long[]>();
        for (var event : usage) {
            var snapshot = previous.get(event.userId());
            if (snapshot == null || snapshot.priorAt() == null || event.probe() || !"wallet".equals(event.billing())) continue;
            // Ignore events near snapshot boundaries where request settlement and wallet observation may overlap.
            boolean first = event.at() > snapshot.priorAt() + 30 && event.at() < snapshot.at() - 30;
            boolean second = event.at() > snapshot.at() + 30 && event.at() < at - 30;
            if (first || second) {
                var amounts = debits.computeIfAbsent(event.userId(), ignored -> new long[2]);
                int interval = first ? 0 : 1;
                amounts[interval] = Math.addExact(amounts[interval], event.quota());
            }
        }
        for (var wallet : wallets) {
            WalletStamp old = previous.get(wallet.id());
            if (old == null || old.priorAt() == null || old.priorQuota() == null
                || at - old.priorAt() > MAX_SNAPSHOT_GAP || at - old.at() < 120 || at <= old.at()
                || !redemptions.ok() || !topups.ok()) continue;
            Long rankingQuota = rewardTotal(stableRewards, wallet.id());
            if (trackRewards && (rankingQuota == null || old.rankingQuota() == null || old.priorRankingQuota() == null))
                continue;
            long[] spent = debits.get(wallet.id());
            long first = spent == null ? 0 : spent[0];
            long total = spent == null ? 0 : Math.addExact(first, spent[1]);
            long confirmedIncrease = confirmedIncrease(
                Math.addExact(wallet.quota(), total) - (trackRewards ? rankingQuota : 0),
                Math.addExact(old.quota(), first) - (trackRewards ? old.rankingQuota() : 0),
                old.priorQuota() - (trackRewards ? old.priorRankingQuota() : 0));
            if (confirmedIncrease >= alertQuota
                && creditTimes.getOrDefault(wallet.id(), 0L) < old.priorAt() - CREDIT_GRACE_SECONDS) {
                issue(source, "wallet:" + wallet.id() + ":" + old.priorAt(), "BALANCE_INCREASE", "REVIEW", wallet.id(),
                    "计入同期已记录的钱包消费 " + total + " quota 后，两次快照均显示增额至少 " + confirmedIncrease
                        + (trackRewards ? " quota，已扣除实际排行榜奖励，" : " quota，")
                        + "近期未匹配充值或兑换。请核对其他赠送、返利、人工调整及预扣释放。", at, true);
            }
        }
        db.batchUpdate("""
            UPDATE finance_wallet SET prior_quota=quota, prior_at=observed_at, prior_ranking_quota=ranking_quota,
                quota=?, observed_at=?, ranking_quota=?, username=COALESCE(NULLIF(?,''),username)
            WHERE source=? AND user_id=? AND observed_at<=?
            """, wallets.stream().filter(wallet -> previous.containsKey(wallet.id())).toList(), 200, (ps, wallet) -> {
            ps.setLong(1, wallet.quota()); ps.setLong(2, at); ps.setObject(3, rewardTotal(stableRewards, wallet.id()));
            ps.setString(4, wallet.username()); ps.setString(5, source); ps.setLong(6, wallet.id()); ps.setLong(7, at - 120);
        });
        db.batchUpdate("""
            INSERT INTO finance_wallet(source,user_id,quota,observed_at,ranking_quota,username) VALUES (?,?,?,?,?,?)
            """, wallets.stream().filter(wallet -> !previous.containsKey(wallet.id())).toList(), 200, (ps, wallet) -> {
            ps.setString(1, source); ps.setLong(2, wallet.id()); ps.setLong(3, wallet.quota()); ps.setLong(4, at);
            ps.setObject(5, rewardTotal(stableRewards, wallet.id())); ps.setString(6, wallet.username());
        });
    }

    private static Map<Long, Long> stableRewardTotals(Read<RankingRewardReader.Reward> before,
                                                      Read<RankingRewardReader.Reward> after) {
        if (!before.ok() || !after.ok()) return null;
        var prior = rewardTotals(before.items());
        var current = rewardTotals(after.items());
        // A settlement during the wallet read makes the reward component of that user's snapshot ambiguous.
        prior.keySet().forEach(user -> current.putIfAbsent(user, 0L));
        current.replaceAll((user, total) -> total.equals(prior.getOrDefault(user, 0L)) ? total : null);
        return current;
    }

    private static Map<Long, Long> rewardTotals(List<RankingRewardReader.Reward> rewards) {
        var totals = new HashMap<Long, Long>();
        rewards.forEach(reward -> totals.merge(reward.userId(), reward.quota(), Long::sum));
        return totals;
    }

    private static Long rewardTotal(Map<Long, Long> stableRewards, long user) {
        return stableRewards == null ? null : stableRewards.getOrDefault(user, 0L);
    }

    private static long confirmedIncrease(long quota, long previousQuota, long baseline) {
        return Math.min(quota, previousQuota) - baseline;
    }

    private void checkCards(String source, long at) {
        db.query("""
            SELECT c.redemption_id, c.order_no, c.expected_quota, r.user_id, r.quota, r.redeemed_at, s.paid_fen, s.refund_fen
            FROM finance_card c JOIN finance_sale s ON c.source=s.source AND c.order_no=s.order_no
            LEFT JOIN finance_redemption r ON c.source=r.source AND c.redemption_id=r.redemption_id
            WHERE c.source=?
            """, rs -> {
            long id = rs.getLong(1), user = rs.getLong(4), redeemedAt = rs.getLong(6);
            String order = rs.getString(2);
            if (rs.getObject(5) == null) {
                issue(source, "missing:" + id, "CARD_MISSING", "REVIEW", null,
                    "订单 " + order + " 的兑换码 ID " + id + " 未出现在 New API 记录中。", at, false);
                return;
            }
            long expected = rs.getLong(3), actual = rs.getLong(5);
            if (expected > 0 && expected != actual) issue(source, "quota:" + id, "CARD_QUOTA", "HIGH",
                user > 0 ? user : null, "订单 " + order + " 的兑换码 #" + id + " 面额应为 "
                    + expected + " quota，New API 记录为 " + actual + " quota。", at, true);
            long paid = rs.getLong(7), refunded = rs.getLong(8);
            if (refunded > 0 && redeemedAt > 0 && user > 0) {
                issue(source, "refund:" + id, "REFUNDED_CARD", refunded == paid ? "HIGH" : "REVIEW", user,
                    "订单 " + order + (refunded == paid ? "已全额退款" : "已部分退款") + "，兑换码 #" + id
                        + " 有 " + actual + " quota 的兑换记录，请核对是否已回收额度。", at, true);
            }
        }, source);
        for (String rule : List.of("CARD_MISSING", "CARD_QUOTA", "REFUNDED_CARD")) resolve(source, rule, at, at);
    }

    private void status(String source, String dataset, long at, String problem) {
        int updated = db.update("""
            UPDATE finance_sync SET checked_at=?, successful_at=COALESCE(?, successful_at), problem=?
            WHERE source=? AND dataset=?
            """, at, problem == null ? at : null, problem, source, dataset);
        if (updated == 0) db.update("INSERT INTO finance_sync VALUES (?,?,?,?,?)",
            source, dataset, at, problem == null ? at : null, problem);
        if (problem != null) issue(source, "source:" + dataset, "SOURCE_ERROR", "DATA", null,
            dataset + " · " + problem, at, true);
        else db.update("UPDATE finance_issue SET resolved_at=? WHERE source=? AND issue_key=? AND resolved_at IS NULL",
            at, source, "source:" + dataset);
    }

    void saveUpstream(String source, JsonNode sample) {
        long id = sample.path("id").asLong(), at = sample.path("checked_at").asLong();
        if (id <= 0 || at <= 0) throw new IllegalArgumentException("上游渠道或采集时间无效");
        var previous = db.query("""
            SELECT payload FROM finance_upstream_observation WHERE source=? AND channel_id=?
            ORDER BY observed_at DESC LIMIT 1
            """, (rs,n) -> upstreamJson(rs.getString(1)), source,id);
        if (!previous.isEmpty()) {
            var old = previous.get(0);
            if (at <= old.path("checked_at").asLong()) return;
            boolean same = sample.path("provider").equals(old.path("provider"))
                && sample.path("identity").equals(old.path("identity"));
            if (same) {
                var changes = new java.util.ArrayList<String>();
                if (old.has("effective_multiplier") && sample.has("effective_multiplier")
                    && !old.get("effective_multiplier").equals(sample.get("effective_multiplier"))) {
                    changes.add("生效倍率 " + old.get("effective_multiplier") + " → " + sample.get("effective_multiplier"));
                }
                var before = old.path("group_ratios");
                var after = sample.path("group_ratios");
                if (before.isObject() && after.isObject()) {
                    var groups = new java.util.TreeSet<String>();
                    before.fieldNames().forEachRemaining(groups::add);
                    after.fieldNames().forEachRemaining(groups::add);
                    for (String group : groups) {
                        String from = groupRatio(before.path(group));
                        String to = groupRatio(after.path(group));
                        if (!from.equals(to)) changes.add("分组「" + group + "」：" + from + " → " + to);
                    }
                }
                if (old.has("pricing") && sample.has("pricing") && !old.get("pricing").equals(sample.get("pricing")))
                    changes.add("模型计费规则已调整");
                if (!changes.isEmpty())
                    issue(source,"rate:"+id+":"+at,"UPSTREAM_RATE","REVIEW",null,
                        channelLabel(id,sample,old) + "计费变更\n" + String.join("\n",changes),at,true);
                boolean grouped = sample.has("site_id");
                String balance = grouped ? "site_balance" : "balance";
                String spend = grouped ? "site_cost" : "key_cost";
                boolean comparable = !grouped || (sample.path("cost_complete").asBoolean() && old.path("cost_complete").asBoolean()
                    && sample.path("wallet_channel").equals(old.path("wallet_channel"))
                    && sample.path("key_set").equals(old.path("key_set")));
                if (comparable && sample.path(balance).isNumber() && old.path(balance).isNumber()
                    && sample.path(spend).isNumber() && old.path(spend).isNumber()) {
                    var decrease = old.get(balance).decimalValue().subtract(sample.get(balance).decimalValue());
                    var billed = sample.get(spend).decimalValue().subtract(old.get(spend).decimalValue());
                    if (billed.signum() >= 0 && decrease.subtract(billed).compareTo(BigDecimal.ONE)>0)
                        issue(source,"upstream-balance:"+id+":"+at,"UPSTREAM_BALANCE","REVIEW",null,
                            "上游 "+sample.path("site").asText("#"+id)+" 的账户余额减少 "+plainAmount(decrease)+" 刀，同期已关联密钥扣费增加 "+plainAmount(billed)+
                            " 刀。差额超过 1 刀，请核对余额调整。",at,true);
                }
            }
        }
        db.update("INSERT INTO finance_upstream_observation VALUES (?,?,?,?)",source,id,at,sample.toString());
        if(sample.path("balance").isNumber()) evaluateBalanceAlert(source,id,
            sample.path("name").asText(""),sample.path("balance").decimalValue(),at);
        LocalDate day = Instant.ofEpochSecond(at).atZone(ZONE).toLocalDate();
        sample.path("model_costs").fields().forEachRemaining(entry -> {
            var cost = entry.getValue();
            if (!cost.isNumber() || entry.getKey().length()>512 || cost.decimalValue().signum()<0 ||
                cost.decimalValue().compareTo(new BigDecimal("1E14"))>=0) return;
            int changed = db.update("UPDATE finance_observed_rate SET unit_cost=? WHERE source=? AND channel_id=? AND model=? AND observation_date=?",
                cost.decimalValue(),source,id,entry.getKey(),day);
            if (changed==0) db.update("INSERT INTO finance_observed_rate VALUES (?,?,?,?,?)",source,id,entry.getKey(),day,cost.decimalValue());
        });
    }

    private static String groupRatio(JsonNode value) {
        return value.isNumber() ? plainAmount(value.decimalValue()) + " 倍" : "未设置";
    }

    private String channelLabel( long id, JsonNode sample, JsonNode old) {
        String name = sample.path("name").asText("");
        if (name.isBlank()) name = old.path("name").asText("");
        if (name.isBlank()) {
            var names = db.queryForList("""
                SELECT email_masked FROM managed_accounts
                WHERE project_code='new-api' AND external_account_id=?
                """, String.class, Long.toString(id));
            name = names.stream().filter(Objects::nonNull).findFirst().orElse("");
        }
        return name.isBlank() ? "渠道 #" + id : "渠道「" + name + "」";
    }

    private JsonNode upstreamJson(String text) throws java.sql.SQLException {
        try { return mapper.readTree(text); }
        catch (java.io.IOException e) { throw new java.sql.SQLException("上游快照格式异常",e); }
    }

    private void issue(String source, String key, String rule, String severity, Long user, String evidence,
                       long at, boolean notify) {
        var old = db.query("SELECT severity,resolved_at FROM finance_issue WHERE source=? AND issue_key=?",
            (rs, row) -> new PriorIssue(rs.getString(1), rs.getObject(2) != null), source, key);
        boolean newlyOpened = old.isEmpty() || old.get(0).resolved();
        if (old.isEmpty()) db.update("""
            INSERT INTO finance_issue(source,issue_key,rule,severity,user_id,evidence,opened_at,seen_at)
            VALUES (?,?,?,?,?,?,?,?)
            """, source, key, rule, severity, user, evidence, at, at);
        else if (newlyOpened) db.update("""
            UPDATE finance_issue SET severity=?,user_id=?,evidence=?,opened_at=?,seen_at=?,resolved_at=NULL,acknowledged_at=NULL
            WHERE source=? AND issue_key=?
            """, severity, user, evidence, at, at, source, key);
        else db.update("UPDATE finance_issue SET severity=?,user_id=?,evidence=?,seen_at=? WHERE source=? AND issue_key=?",
            severity, user, evidence, at, source, key);
        if (notify && (newlyOpened || "HIGH".equals(severity) && !"HIGH".equals(old.get(0).severity()))) {
            // Avoid sending a wave of messages during the first deployment or a large historical import.
            Long recent = db.queryForObject("""
                SELECT COUNT(*) FROM finance_issue WHERE source=? AND rule=? AND opened_at BETWEEN ? AND ?
                """, Long.class, source, rule, at - 300, at);
            if ("MANUAL_CREDIT".equals(rule) || (recent != null && recent <= 3)) alerts.queueFinanceAlert("[PoolGuard] 资金与额度核查",
                (user == null ? "" : "用户 #" + user + " · ") + displayEvidence(evidence, source, at) + "\n详情：PoolGuard → 资金与额度");
        }
    }

    private static String plainAmount(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    private static final java.util.regex.Pattern UPSTREAM_AMOUNT = java.util.regex.Pattern.compile(
        "(账户余额减少 |扣费增加 )(-?\\d+(?:\\.\\d+)?(?:[Ee][+-]?\\d+)?)(?: 刀)?(?=[，。])");

    static String formatUpstreamEvidence(String evidence) {
        return UPSTREAM_AMOUNT.matcher(evidence).replaceAll(m ->
            m.group(1) + plainAmount(new BigDecimal(m.group(2))) + " 刀")
            .replace("差额超过 1 个上游额度", "差额超过 1 刀");
    }

    private String displayEvidence(String evidence, String source, long at) {
        if (!evidence.contains(" quota")) return evidence;
        var day = Instant.ofEpochSecond(at).atZone(ZONE).toLocalDate();
        var units = db.query("SELECT quota_per_unit FROM finance_review WHERE source=? AND review_date<=? AND quota_per_unit>0 ORDER BY review_date DESC LIMIT 1",
            (rs,n) -> rs.getBigDecimal(1),source,day).stream().findFirst().orElse(null);
        return formatQuotaEvidence(evidence,units);
    }

    static String formatQuotaEvidence(String evidence, BigDecimal units) {
        String amounts = evidence.replaceAll("余额由 (-?\\d+) 调整为", "余额由 $1 quota 调整为");
        return java.util.regex.Pattern.compile("(-?\\d+) quota").matcher(amounts).replaceAll(match ->
            units == null || units.signum() <= 0 ? "待同步换算比例" : new BigDecimal(match.group(1))
                .divide(units,10,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " 刀");
    }

    private void resolve(String source, String rule, long before, long at) {
        db.update("UPDATE finance_issue SET resolved_at=? WHERE source=? AND rule=? AND resolved_at IS NULL AND seen_at<?",
            at, source, rule, before);
    }

    public Map<String, Object> dashboard(LocalDate day, boolean openOnly, int page, String issueKind,
                                         int detailPage, boolean onlyUnmatched) {
        if (page < 1 || page > 10000 || detailPage < 1 || detailPage > 10000)
            throw new IllegalArgumentException("页码无效");
        LocalDate today = LocalDate.now(ZONE);
        var api = client();
        String source = api.source();
        if (day == null) {
            long todayStart = today.atStartOfDay(ZONE).toEpochSecond();
            long tomorrowStart = today.plusDays(1).atStartOfDay(ZONE).toEpochSecond();
            Boolean activity = db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM finance_redemption WHERE source=? AND redeemed_at>=? AND redeemed_at<?)
                    OR EXISTS (SELECT 1 FROM finance_sale WHERE source=? AND paid_at>=? AND paid_at<?)
                    OR EXISTS (SELECT 1 FROM finance_liandong_order WHERE source=? AND paid_at>=? AND paid_at<?)
                    OR EXISTS (SELECT 1 FROM finance_report WHERE source=? AND report_date=? AND consumption_count>0)
                """, Boolean.class, source, todayStart, tomorrowStart, source, todayStart, tomorrowStart,
                source, todayStart, tomorrowStart, source, today);
            day = Boolean.TRUE.equals(activity) ? today : today.minusDays(1);
        }
        if (day.isBefore(LocalDate.of(2000, 1, 1)) || day.isAfter(today))
            throw new IllegalArgumentException("对账日期无效");
        long from = day.atStartOfDay(ZONE).toEpochSecond();
        long end = day.plusDays(1).atStartOfDay(ZONE).toEpochSecond();
        var result = new HashMap<String, Object>();
        result.put("day", day);
        result.put("today", today);
        result.put("channelDailyUsage",db.queryForList("""
            SELECT channel_id,SUM(CASE WHEN is_probe THEN 0 ELSE quota END) AS user_quota,
                SUM(CASE WHEN is_probe THEN quota ELSE 0 END) AS probe_quota
            FROM finance_usage_detail WHERE source=? AND report_date=? GROUP BY channel_id
            """,source,day));
        result.put("upstreams", db.query("""
            SELECT o.payload FROM finance_upstream_observation o JOIN (
                SELECT channel_id,MAX(observed_at) AS latest FROM finance_upstream_observation
                WHERE source=? AND observed_at>=? AND observed_at<? GROUP BY channel_id
            ) d ON o.channel_id=d.channel_id AND o.observed_at=d.latest WHERE o.source=? ORDER BY o.channel_id
            """, (rs,n) -> upstreamJson(rs.getString(1)),source,from,end,source));
        result.put("automatic", automatic);
        boolean trackRewards = rankingRewards.configuredFor(source);
        result.put("configured", (api.enabled() || liandong.configured() || trackRewards) && !demo);
        result.put("running", running.get());
        result.put("threshold", alertQuota);
        result.put("rankingRewardsConfigured", trackRewards);
        result.put("rankingRewards", db.queryForMap("""
            SELECT COUNT(*) AS records, COUNT(CASE WHEN awarded_quota>0 THEN 1 END) AS users,
                COALESCE(SUM(awarded_quota),0) AS quota
            FROM finance_ranking_reward WHERE source=? AND ranking_date=?
            """, source, day));
        result.put("rankingRewardDetails", db.queryForList("""
            SELECT user_id,position,awarded_quota,awarded_at FROM finance_ranking_reward
            WHERE source=? AND ranking_date=? ORDER BY position
            """, source, day));
        var liandongState = db.queryForList("""
            SELECT checked_at,successful_at,problem FROM finance_sync WHERE source=? AND dataset='LIANDONG_ORDERS'
            """, source).stream().findFirst().orElse(Map.of());
        result.put("liandongConfigured", liandong.configured() && !demo);
        result.put("liandongConnected", liandong.configured() && !demo && liandongState.get("successful_at") instanceof Number last
            && last.longValue() >= Instant.now().getEpochSecond() - 1800 && liandongState.get("problem") == null);
        result.put("liandongState", liandongState);
        result.put("liandongCoveredDay", liandongState.get("successful_at") instanceof Number last
            && !day.isBefore(Instant.ofEpochSecond(last.longValue()).atZone(ZONE).toLocalDate().minusDays(LIANDONG_LOOKBACK_DAYS))
            && !day.isAfter(Instant.ofEpochSecond(last.longValue()).atZone(ZONE).toLocalDate()));
        var browserStatements = db.queryForList("SELECT order_day,checked_at,order_count FROM finance_browser_statement WHERE source=? AND order_day=?",source,day);
        if (!browserStatements.isEmpty()) {
            var statement=browserStatements.get(0);
            result.put("browserStatement",statement);
            result.put("liandongConfigured",true);
            result.put("liandongConnected",true);
            result.put("liandongState",Map.of("successful_at",statement.get("checked_at")));
            result.put("liandongCoveredDay",true);
        }
        result.put("liandongTotals", db.queryForMap("""
            SELECT COUNT(*) AS orders,
                COUNT(CASE WHEN upstream_status=1 THEN 1 END) AS paid_orders,
                COALESCE(SUM(CASE WHEN upstream_status=1 THEN amount_fen ELSE 0 END),0) AS paid_fen
            FROM finance_liandong_order
            WHERE source=? AND (CASE WHEN paid_at>0 THEN paid_at ELSE created_at END)>=?
                AND (CASE WHEN paid_at>0 THEN paid_at ELSE created_at END)<?
            """, source, from, end));
        result.put("liandongOrders", db.queryForList("""
            SELECT order_no,created_at,paid_at,amount_fen,upstream_status,checked_at FROM finance_liandong_order
            WHERE source=? AND (CASE WHEN paid_at>0 THEN paid_at ELSE created_at END)>=?
                AND (CASE WHEN paid_at>0 THEN paid_at ELSE created_at END)<?
            ORDER BY created_at DESC,order_no DESC LIMIT 25 OFFSET ?
            """, source, from, end, (detailPage - 1) * 25));
        result.put("review", db.queryForList("""
            SELECT checked_at,wallet_count,redemptions_ready,topups_ready FROM finance_review WHERE source=? AND review_date=?
            """, source, day).stream().findFirst().orElse(Map.of()));
        result.put("quotaPerUnit", db.query("""
            SELECT quota_per_unit FROM finance_review WHERE source=? AND review_date<=? AND quota_per_unit IS NOT NULL
            ORDER BY checked_at DESC LIMIT 1
            """, (rs, n) -> rs.getBigDecimal(1), source, day).stream().findFirst().orElse(null));
        result.put("reviewFindings", db.queryForMap("""
            SELECT COUNT(CASE WHEN rule IN ('CARD_MISSING','CARD_QUOTA','REFUNDED_CARD','CARD_BINDING_CONFLICT',
                'ORDER_SOURCE_CONFLICT','LIANDONG_DELIVERY_CONFLICT') THEN 1 END) AS order_findings,
                COUNT(DISTINCT CASE WHEN user_id IS NOT NULL THEN user_id END) AS flagged_users
            FROM finance_issue WHERE source=? AND opened_at>=? AND opened_at<? AND severity IN ('HIGH','REVIEW')
            """, source, from, end));
        result.put("unmappedDeliveries", db.queryForObject("""
            SELECT COUNT(*) FROM finance_delivered_card d JOIN finance_sale s ON d.source=s.source AND d.order_no=s.order_no
            WHERE d.source=? AND s.paid_at>=? AND s.paid_at<? AND NOT EXISTS (
                SELECT 1 FROM finance_redemption r JOIN finance_card c ON r.source=c.source AND r.redemption_id=c.redemption_id
                WHERE r.source=d.source AND r.code_fingerprint=d.code_fingerprint AND c.order_no=d.order_no)
            """, Long.class, source, from, end));
        result.put("sources", db.queryForList("""
            SELECT dataset, checked_at, successful_at, problem FROM finance_sync WHERE source=? ORDER BY dataset
            """, source));
        BigDecimal feePercent = db.queryForList("""
            SELECT percent_rate FROM finance_liandong_fee WHERE source=? AND effective_date<=?
            ORDER BY effective_date DESC LIMIT 1
            """, BigDecimal.class, source, day).stream().findFirst().orElse(BigDecimal.valueOf(3));
        result.put("liandongFeePercent",feePercent);
        result.put("sales", db.queryForMap("""
            SELECT COUNT(*) AS orders, COALESCE(SUM(s.paid_fen),0) AS paid_fen, SUM(s.refund_fen) AS refund_fen,
                COUNT(s.refund_fen) AS known_refunds, COALESCE(SUM(s.fee_fen),0) AS fee_fen,
                CASE WHEN COUNT(*) = COUNT(s.refund_fen) THEN COALESCE(SUM(s.paid_fen - s.refund_fen - s.fee_fen),0) END AS net_fen,
                COUNT(CASE WHEN EXISTS (SELECT 1 FROM finance_card c WHERE c.source=s.source AND c.order_no=s.order_no) THEN 1 END) AS bound_orders
            FROM (SELECT sale.*, ROUND(paid_fen * CAST(? AS NUMERIC(7,4)) / 100, 0) AS fee_fen
                  FROM finance_sale sale WHERE source=? AND paid_at>=? AND paid_at<?) s
            """, feePercent, source, from, end));
        result.put("cards", db.queryForMap("""
            SELECT COUNT(*) AS cards, COUNT(CASE WHEN r.redeemed_at>0 THEN 1 END) AS redeemed,
                COUNT(CASE WHEN r.redemption_id IS NULL THEN 1 END) AS missing
            FROM finance_card c JOIN finance_sale s ON c.source=s.source AND c.order_no=s.order_no
            LEFT JOIN finance_redemption r ON r.source=c.source AND r.redemption_id=c.redemption_id
            WHERE s.source=? AND s.paid_at>=? AND s.paid_at<?
            """, source, from, end));
        result.put("redemptions", db.queryForMap("""
            SELECT COUNT(*) AS codes, COALESCE(SUM(r.quota),0) AS quota, COUNT(DISTINCT r.user_id) AS users,
                COUNT(CASE WHEN c.redemption_id IS NULL THEN 1 END) AS unmatched
            FROM finance_redemption r LEFT JOIN finance_card c ON r.source=c.source AND r.redemption_id=c.redemption_id
            WHERE r.source=? AND r.redeemed_at>=? AND r.redeemed_at<?
            """, source, from, end));
        String redemptionFilter = onlyUnmatched ? " AND c.redemption_id IS NULL" : "";
        result.put("redemptionDetails", db.queryForList("""
            SELECT r.redemption_id, r.user_id, r.quota, r.redeemed_at, c.order_no, c.expected_quota,
                s.refund_fen, w.quota AS wallet_quota, w.observed_at AS wallet_observed_at
            FROM finance_redemption r LEFT JOIN finance_card c ON r.source=c.source AND r.redemption_id=c.redemption_id
            LEFT JOIN finance_sale s ON s.source=c.source AND s.order_no=c.order_no
            LEFT JOIN finance_wallet w ON w.source=r.source AND w.user_id=r.user_id
            WHERE r.source=? AND r.redeemed_at>=? AND r.redeemed_at<?
            """ + redemptionFilter + " ORDER BY r.redeemed_at DESC, r.redemption_id DESC LIMIT 25 OFFSET ?",
            source, from, end, (detailPage - 1) * 25));
        result.put("saleDetails", db.queryForList("""
            SELECT s.order_no, s.paid_at, s.paid_fen, s.refund_fen, COUNT(c.redemption_id) AS cards,
                COUNT(CASE WHEN r.redeemed_at>0 THEN 1 END) AS redeemed,
                COUNT(CASE WHEN c.redemption_id IS NOT NULL AND r.redemption_id IS NULL THEN 1 END) AS missing
            FROM finance_sale s LEFT JOIN finance_card c ON c.source=s.source AND c.order_no=s.order_no
            LEFT JOIN finance_redemption r ON r.source=c.source AND r.redemption_id=c.redemption_id
            WHERE s.source=? AND s.paid_at>=? AND s.paid_at<?
            GROUP BY s.order_no, s.paid_at, s.paid_fen, s.refund_fen
            ORDER BY s.paid_at DESC, s.order_no DESC LIMIT 25 OFFSET ?
            """, source, from, end, (detailPage - 1) * 25));
        result.put("usage", db.queryForList("""
            SELECT checked_at, consumption_count, wallet_quota, subscription_quota, unclassified_quota, problem
            FROM finance_report WHERE source=? AND report_date=?
            """, source, day).stream().findFirst().orElse(Map.of()));
        result.put("userUsage", db.queryForList("""
            SELECT user_id, COUNT(*) AS requests, SUM(quota) AS quota, SUM(tokens) AS tokens
            FROM finance_usage_detail WHERE source=? AND report_date=? AND is_probe=FALSE
            GROUP BY user_id ORDER BY SUM(quota) DESC,user_id LIMIT 25 OFFSET ?
            """, source, day, (detailPage - 1) * 25));
        result.put("channelModels", db.queryForList("""
            SELECT channel_id,model,COUNT(*) AS requests,
                   SUM(CASE WHEN is_probe THEN 0 ELSE quota END) AS user_quota,
                   SUM(CASE WHEN is_probe THEN quota ELSE 0 END) AS probe_quota,
                   SUM(tokens) AS tokens
            FROM finance_usage_detail WHERE source=? AND report_date=?
            GROUP BY channel_id,model ORDER BY SUM(quota) DESC,channel_id,model LIMIT 25 OFFSET ?
            """, source, day, (detailPage - 1) * 25));
        result.put("channelModelCount", db.queryForObject("""
            SELECT COUNT(*) FROM (SELECT channel_id,model FROM finance_usage_detail
                WHERE source=? AND report_date=? GROUP BY channel_id,model) grouped
            """, Long.class, source, day));
        result.put("financeChannels",db.queryForList("""
            SELECT external_account_id AS channel_id,
                   COALESCE(NULLIF(MAX(email_masked),''),'渠道 #' || external_account_id) AS channel_name
            FROM managed_accounts
            WHERE project_code='new-api' AND source_present=TRUE
            GROUP BY external_account_id
            ORDER BY LOWER(MAX(email_masked)),external_account_id
            """));
        var policies = db.queryForList("""
            SELECT p.channel_id,p.free,p.units_per_yuan,p.excluded_from_profit,p.effective_date FROM finance_channel_policy p WHERE p.source=?
            AND p.effective_date=(SELECT MAX(h.effective_date) FROM finance_channel_policy h
            WHERE h.source=p.source AND h.channel_id=p.channel_id AND h.effective_date<=?)
            """,source,day);
        result.put("channelPolicies", policies);
        result.put("freeChannels", policies.stream().filter(p -> Boolean.TRUE.equals(p.get("free"))).map(p -> p.get("channel_id")).toList());
        result.put("balanceAlerts", db.queryForList("""
            SELECT channel_id,enabled,threshold,recipient,below_threshold,last_balance,last_observed_at,last_notified_at
            FROM finance_balance_alert WHERE source=? ORDER BY channel_id
            """,source));
        result.put("balanceAlertSettings",balanceAlertSettings(source));
        result.put("balanceAlertTransport",alerts.transportStatus());
        result.put("margin", db.queryForMap("""
            SELECT COUNT(*) AS total_groups, COUNT(unit_cost) AS priced_groups,
                SUM(user_quota) AS user_quota, SUM(self_quota) AS self_quota,
                SUM(CASE WHEN unit_cost IS NOT NULL THEN user_quota ELSE 0 END) AS priced_user_quota,
                SUM(all_tokens*unit_cost/1000000.0) AS estimated_cost,
                SUM(self_tokens*unit_cost/1000000.0) AS estimated_self_cost,
                SUM(probe_tokens*unit_cost/1000000.0) AS estimated_probe_cost
            FROM (SELECT g.*, CASE WHEN p.free THEN 0 ELSE COALESCE(r.cost_per_million_tokens,a.unit_cost / COALESCE(p.units_per_yuan,1)) END AS unit_cost
            FROM (SELECT d.source,channel_id,model,
                         SUM(CASE WHEN is_probe OR owner.user_id IS NOT NULL THEN 0 ELSE d.quota END) AS user_quota,
                         SUM(CASE WHEN NOT is_probe AND owner.user_id IS NOT NULL THEN d.quota ELSE 0 END) AS self_quota,
                         SUM(CASE WHEN NOT is_probe AND owner.user_id IS NOT NULL THEN tokens ELSE 0 END) AS self_tokens,
                         SUM(tokens) AS all_tokens,SUM(CASE WHEN is_probe THEN tokens ELSE 0 END) AS probe_tokens
                  FROM finance_usage_detail d LEFT JOIN finance_wallet owner
                    ON owner.source=d.source AND owner.user_id=d.user_id AND owner.username='minghe'
                  WHERE d.source=? AND report_date=? AND NOT EXISTS (
                      SELECT 1 FROM finance_channel_policy excluded
                      WHERE excluded.source=d.source AND excluded.channel_id=d.channel_id
                        AND excluded.effective_date=(SELECT MAX(h.effective_date) FROM finance_channel_policy h
                            WHERE h.source=d.source AND h.channel_id=d.channel_id AND h.effective_date<=?)
                        AND excluded.excluded_from_profit=TRUE)
                  GROUP BY d.source,channel_id,model) g
            LEFT JOIN finance_daily_rate r ON g.source=r.source AND g.channel_id=r.channel_id AND g.model=r.model
                 AND r.effective_date=(SELECT MAX(h.effective_date) FROM finance_daily_rate h
                     WHERE h.source=g.source AND h.channel_id=g.channel_id AND h.model=g.model AND h.effective_date<=?)
            LEFT JOIN finance_observed_rate a ON a.source=g.source AND a.channel_id=g.channel_id
                 AND a.model=g.model AND a.observation_date=?
            LEFT JOIN finance_channel_policy p ON p.source=g.source AND p.channel_id=g.channel_id
                AND p.effective_date=(SELECT MAX(h.effective_date) FROM finance_channel_policy h
                    WHERE h.source=g.source AND h.channel_id=g.channel_id AND h.effective_date<=?)) priced
            """, source, day, day, day, day, day));
        result.put("usageUsers", db.queryForObject("""
            SELECT COUNT(DISTINCT user_id) FROM finance_usage_detail WHERE source=? AND report_date=? AND is_probe=FALSE
            """, Long.class, source, day));
        result.put("pendingRisks", db.queryForObject("""
            SELECT COUNT(*) FROM finance_issue WHERE source=? AND severity IN ('HIGH','REVIEW')
            AND resolved_at IS NULL AND acknowledged_at IS NULL
            """, Long.class, source));
        String filter = openOnly ? " AND resolved_at IS NULL AND acknowledged_at IS NULL" : "";
        filter += switch (issueKind) {
            case "risk" -> " AND severity IN ('HIGH','REVIEW')";
            case "audit" -> " AND severity='INFO'";
            case "all" -> "";
            default -> throw new IllegalArgumentException("异常类型无效");
        };
        var issues = db.queryForList("""
            SELECT issue_key,rule,severity,i.user_id,w.username,evidence,opened_at,seen_at,resolved_at,acknowledged_at
            FROM finance_issue i LEFT JOIN finance_wallet w ON w.source=i.source AND w.user_id=i.user_id
            WHERE i.source=?
            """ + filter + " ORDER BY seen_at DESC, issue_key LIMIT 30 OFFSET ?", source, (page - 1) * 30);
        var channelNames = new HashMap<String,String>();
        for (var row : issues) {
            if (List.of("UPSTREAM_RATE", "UPSTREAM_BALANCE").contains(row.get("rule"))) {
                String[] parts = row.get("issue_key").toString().split(":");
                if (parts.length == 3 && parts[1].matches("[0-9]{1,18}")) {
                    row.put("channel_id", parts[1]);
                    row.put("channel_name", channelNames.computeIfAbsent(parts[1], id -> {
                        var names = db.query("""
                            SELECT payload FROM finance_upstream_observation WHERE source=? AND channel_id=?
                            ORDER BY observed_at DESC LIMIT 1
                            """, (rs,n) -> upstreamJson(rs.getString(1)).path("name").asText(""), source, Long.parseLong(id));
                        if (!names.isEmpty() && !names.get(0).isBlank()) return names.get(0);
                        return db.queryForList("""
                            SELECT email_masked FROM managed_accounts WHERE project_code='new-api' AND external_account_id=?
                            """, String.class, id).stream().filter(Objects::nonNull).findFirst().orElse("");
                    }));
                }
            }
            String evidence = (String)row.get("evidence");
            row.put("evidence", "UPSTREAM_BALANCE".equals(row.get("rule")) ? formatUpstreamEvidence(evidence)
                : displayEvidence(evidence,source,((Number)row.get("seen_at")).longValue()));
        }
        result.put("issues", issues);
        result.put("issueTotal", db.queryForObject("SELECT COUNT(*) FROM finance_issue WHERE source=?" + filter, Long.class, source));
        return result;
    }

    public record SaleRow(String orderNo, String paidAt, Long paidFen, Long refundFen, Long redemptionId,
                          Long expectedQuota, String codeFingerprint) {
        public SaleRow(String orderNo, String paidAt, Long paidFen, Long refundFen, Long redemptionId, Long expectedQuota) {
            this(orderNo, paidAt, paidFen, refundFen, redemptionId, expectedQuota, null);
        }
    }
    private record Sale(long paidAt, long paid, Long refunded) {}
    private record DetailRequest(String number, long paidFen) {}
    private record Card(String order, long expected) {}
    private record DeliveryMatch(String order, long expected, long id, long candidates) {}
    private record WalletStamp(long quota, long at, Long rankingQuota, Long priorQuota, Long priorAt,
                               Long priorRankingQuota) {}
    private record RewardKey(LocalDate date, long userId) {}
    private record PriorIssue(String severity, boolean resolved) {}
    private record SyncStamp(long at, String problem) {}
    private record Read<T>(List<T> items, String problem) { boolean ok() { return problem == null; } }

    public Map<String, Integer> importSales(List<SaleRow> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > 5000) throw new IllegalArgumentException("每次导入 1–5000 行");
        Map<String, Sale> sales = new HashMap<>();
        Map<Long, Card> cards = new HashMap<>();
        Map<String, Card> deliveries = new HashMap<>();
        int line = 1;
        for (var row : rows) {
            line++;
            if (row == null || row.orderNo() == null || !row.orderNo().matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,99}")
                || row.paidFen() == null || row.refundFen() == null || row.paidFen() < 0
                || row.paidFen() > MAX_AMOUNT_FEN || row.refundFen() < 0 || row.refundFen() > row.paidFen()) {
                throw new IllegalArgumentException("第 " + line + " 行订单号或金额无效");
            }
            long paidAt;
            try {
                paidAt = java.time.OffsetDateTime.parse(row.paidAt()).toEpochSecond();
                if (paidAt <= 0 || paidAt > Instant.now().plusSeconds(600).getEpochSecond()) throw new IllegalArgumentException();
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("第 " + line + " 行付款时间无效，请填写带时区的时间");
            }
            Sale sale = new Sale(paidAt, row.paidFen(), row.refundFen());
            Sale previous = sales.putIfAbsent(row.orderNo(), sale);
            if (previous != null && !previous.equals(sale)) throw new IllegalArgumentException("同一订单的付款及退款信息必须一致");
            if (row.codeFingerprint() != null) {
                if (row.redemptionId() != null || !row.codeFingerprint().matches("[a-f0-9]{64}")
                    || row.expectedQuota() != null && (row.expectedQuota() < 1 || row.expectedQuota() > MAX_ID))
                    throw new IllegalArgumentException("第 " + line + " 行发货记录无效");
                var delivery = new Card(row.orderNo(), row.expectedQuota() == null ? 0 : row.expectedQuota());
                Card existing = deliveries.putIfAbsent(row.codeFingerprint(), delivery);
                if (existing != null && !existing.equals(delivery))
                    throw new IllegalArgumentException("第 " + line + " 行卡密对应多个订单或面额");
                continue;
            }
            if (row.redemptionId() == null && row.expectedQuota() == null) continue;
            if (row.redemptionId() == null || row.redemptionId() < 1 || row.redemptionId() > MAX_ID
                || row.expectedQuota() == null || row.expectedQuota() < 1 || row.expectedQuota() > MAX_ID)
                throw new IllegalArgumentException("第 " + line + " 行兑换码 ID 或面额无效");
            var card = new Card(row.orderNo(), row.expectedQuota());
            var preceding = cards.putIfAbsent(row.redemptionId(), card);
            if (preceding != null && !preceding.equals(card)) throw new IllegalArgumentException("同一兑换码 ID 对应了不同订单或面额");
        }
        String source = client().source();
        try (var lease = locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                sales.forEach((order, sale) -> saveSale(source, order, sale));
                cards.forEach((id, card) -> saveCard(source, id, card));
                deliveries.forEach((fingerprint, card) -> saveDelivery(source, fingerprint, card));
                long at = Instant.now().getEpochSecond();
                Long last = db.queryForObject("""
                    SELECT MAX(successful_at) FROM finance_sync WHERE source=? AND dataset='REDEMPTIONS' AND problem IS NULL
                    """, Long.class, source);
                if (last != null && last >= at - 900) {
                    matchDeliveredCards(source, at);
                    checkCards(source, at);
                }
            });
        }
        return Map.of("orders", sales.size(), "cards", cards.size()+deliveries.size());
    }

    private void saveSale(String source, String order, Sale sale) {
        var saved = storedSale(source, order);
        if (saved.isEmpty()) db.update("INSERT INTO finance_sale VALUES (?,?,?,?,?)",
            source, order, sale.paidAt(), sale.paid(), sale.refunded());
        else {
            Sale old = saved.get(0);
            if (sale.paidAt() != old.paidAt() || sale.paid() != old.paid()
                || (old.refunded() != null && sale.refunded() < old.refunded()))
                throw new IllegalArgumentException("订单 " + order + " 的付款信息冲突，或累计退款回退");
            db.update("UPDATE finance_sale SET refund_fen=? WHERE source=? AND order_no=?", sale.refunded(), source, order);
        }
    }

    private List<Sale> storedSale(String source, String order) {
        return db.query("SELECT paid_at,paid_fen,refund_fen FROM finance_sale WHERE source=? AND order_no=?",
            (rs, row) -> new Sale(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class)), source, order);
    }

    private void saveCard(String source, long id, Card card) {
        var saved = storedCard(source, id);
        if (saved.isEmpty()) db.update("INSERT INTO finance_card VALUES (?,?,?,?)", source, id, card.order(), card.expected());
        else if (saved.get(0).order().equals(card.order()) && saved.get(0).expected() == 0 && card.expected() > 0)
            db.update("UPDATE finance_card SET expected_quota=? WHERE source=? AND redemption_id=?", card.expected(), source, id);
        else if (!saved.get(0).equals(card)) throw new IllegalArgumentException("兑换码 ID " + id + " 与已有绑定冲突");
    }

    private List<Card> storedCard(String source, long id) {
        return db.query("SELECT order_no,expected_quota FROM finance_card WHERE source=? AND redemption_id=?",
            (rs, row) -> new Card(rs.getString(1), rs.getLong(2)), source, id);
    }

    private void saveDelivery(String source, String fingerprint, Card card) {
        var saved = storedDelivery(source, fingerprint);
        if (saved.isEmpty()) {
            db.update("INSERT INTO finance_delivered_card VALUES (?,?,?,?)", source, fingerprint, card.order(), card.expected());
        } else if (!saved.get(0).order().equals(card.order())
            || saved.get(0).expected() > 0 && card.expected() > 0 && saved.get(0).expected() != card.expected()) {
            throw new IllegalArgumentException("发货卡密与已导入的订单或面额冲突");
        } else if (saved.get(0).expected() == 0 && card.expected() > 0) {
            db.update("UPDATE finance_delivered_card SET expected_quota=? WHERE source=? AND code_fingerprint=?",
                card.expected(), source, fingerprint);
        }
    }

    private List<Card> storedDelivery(String source, String fingerprint) {
        return db.query("SELECT order_no,expected_quota FROM finance_delivered_card WHERE source=? AND code_fingerprint=?",
            (rs, row) -> new Card(rs.getString(1), rs.getLong(2)), source, fingerprint);
    }

    public record DailyRate(long channelId, String model, LocalDate effectiveDate,
                            BigDecimal costPerMillionTokens) {}

    public record LiandongFee(LocalDate effectiveDate, BigDecimal percent) {}

    public record BalanceAlert(long channelId, boolean enabled, BigDecimal threshold, String recipient) {}

    private record BalanceAlertState(boolean enabled, BigDecimal threshold, String recipient, boolean belowThreshold,
                                     Long lastNotifiedAt) {}

    public record BalanceAlertSettings(String startTime, String endTime, int repeatMinutes) {}

    public void saveBalanceAlert(BalanceAlert alert) {
        if(alert.channelId()<=0 || alert.threshold()==null || alert.threshold().signum()<0
            || alert.threshold().scale()>8 || alert.threshold().compareTo(new BigDecimal("1E16"))>=0)
            throw new IllegalArgumentException("请填写有效渠道和非负余额阈值，最多 8 位小数");
        var recipient=alert.recipient()==null?"":alert.recipient().strip();
        if(alert.enabled() && com.poolguard.alert.NotificationSender.addresses(recipient).size()!=1)
            throw new IllegalArgumentException("启用告警时请填写一个有效收件邮箱");
        if(!recipient.isEmpty() && com.poolguard.alert.NotificationSender.addresses(recipient).size()!=1)
            throw new IllegalArgumentException("请填写一个有效收件邮箱");
        String source=client().source();
        try(var lease=locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                long now=Instant.now().getEpochSecond();
                int updated=db.update("""
                    UPDATE finance_balance_alert SET enabled=?,threshold=?,recipient=?,
                        below_threshold=CASE WHEN ? THEN below_threshold ELSE FALSE END,updated_at=?
                    WHERE source=? AND channel_id=?
                    """,alert.enabled(),alert.threshold(),recipient,alert.enabled(),now,source,alert.channelId());
                if(updated==0) db.update("""
                    INSERT INTO finance_balance_alert(source,channel_id,enabled,threshold,recipient,updated_at)
                    VALUES (?,?,?,?,?,?)
                    """,source,alert.channelId(),alert.enabled(),alert.threshold(),recipient,now);
                evaluateLatestBalanceAlert(source,alert.channelId());
            });
        }
    }

    public void saveBalanceAlertSettings(BalanceAlertSettings settings) {
        java.time.LocalTime start=parseAlertTime(settings.startTime());
        java.time.LocalTime end=parseAlertTime(settings.endTime());
        if(settings.repeatMinutes()<15 || settings.repeatMinutes()>10080)
            throw new IllegalArgumentException("重复提醒间隔需为 15 分钟至 7 天");
        String source=client().source();
        try(var lease=locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                int updated=db.update("""
                    UPDATE finance_balance_alert_settings SET start_time=?,end_time=?,repeat_minutes=?,updated_at=? WHERE source=?
                    """,start.toString(),end.toString(),settings.repeatMinutes(),Instant.now().getEpochSecond(),source);
                if(updated==0) db.update("""
                    INSERT INTO finance_balance_alert_settings(source,start_time,end_time,repeat_minutes,updated_at)
                    VALUES (?,?,?,?,?)
                    """,source,start.toString(),end.toString(),settings.repeatMinutes(),Instant.now().getEpochSecond());
                for(Long channelId:db.queryForList("SELECT channel_id FROM finance_balance_alert WHERE source=? AND enabled=TRUE",Long.class,source))
                    evaluateLatestBalanceAlert(source,channelId);
            });
        }
    }

    private BalanceAlertSettings balanceAlertSettings(String source) {
        var saved=db.query("""
            SELECT start_time,end_time,repeat_minutes FROM finance_balance_alert_settings WHERE source=?
            """,(rs,n)->new BalanceAlertSettings(rs.getString(1),rs.getString(2),rs.getInt(3)),source);
        return saved.isEmpty()?new BalanceAlertSettings("00:00","23:59",1440):saved.get(0);
    }

    private java.time.LocalTime parseAlertTime(String value) {
        try { return java.time.LocalTime.parse(value); }
        catch(RuntimeException e) { throw new IllegalArgumentException("告警时段请填写有效时间"); }
    }

    private void evaluateLatestBalanceAlert(String source,long channelId) {
        var latest=db.query("""
            SELECT payload FROM finance_upstream_observation WHERE source=? AND channel_id=?
            ORDER BY observed_at DESC LIMIT 1
            """,(rs,n)->upstreamJson(rs.getString(1)),source,channelId);
        if(latest.isEmpty()) return;
        var sample=latest.get(0);
        long checked=sample.path("checked_at").asLong();
        if(checked>0 && checked>=Instant.now().getEpochSecond()-1800 && sample.path("balance").isNumber())
            evaluateBalanceAlert(source,channelId,sample.path("name").asText(""),sample.path("balance").decimalValue(),checked);
    }

    private void evaluateBalanceAlert(String source,long channelId,String channelName,BigDecimal balance,long observedAt) {
        var rules=db.query("""
            SELECT enabled,threshold,recipient,below_threshold,last_notified_at FROM finance_balance_alert
            WHERE source=? AND channel_id=?
            """,(rs,n)->new BalanceAlertState(rs.getBoolean(1),rs.getBigDecimal(2),rs.getString(3),
                rs.getBoolean(4),rs.getObject(5)==null?null:rs.getLong(5)),source,channelId);
        if(rules.isEmpty()) return;
        var rule=rules.get(0);
        boolean below=rule.enabled() && balance.compareTo(rule.threshold())<0;
        long now=Instant.now().getEpochSecond();
        var window=balanceAlertSettings(source);
        var start=java.time.LocalTime.parse(window.startTime());
        var end=java.time.LocalTime.parse(window.endTime());
        var localNow=Instant.ofEpochSecond(now).atZone(ZONE).toLocalTime();
        boolean inWindow=start.equals(end) || (start.isBefore(end)
            ? !localNow.isBefore(start) && localNow.isBefore(end)
            : !localNow.isBefore(start) || localNow.isBefore(end));
        boolean entered=below && !rule.belowThreshold();
        boolean reminderDue=rule.lastNotifiedAt()==null || now-rule.lastNotifiedAt()>=(long)window.repeatMinutes()*60;
        if(below && inWindow && (entered || reminderDue)) {
            String name=channelName==null || channelName.isBlank()?"渠道 #"+channelId:channelName.replaceAll("[\\p{Cntrl}]"," ").strip();
            String subject=("[青鸟塔台] 上游余额低于阈值 · "+name).replace('\r',' ').replace('\n',' ');
            String body="上游渠道余额告警\n渠道："+name+"（#"+channelId+")\n当前余额："+plainAmount(balance)+" 刀\n告警阈值："+
                plainAmount(rule.threshold())+" 刀\n采集时间："+Instant.ofEpochSecond(observedAt).atZone(ZONE).toOffsetDateTime()+
                "\n余额恢复到阈值或以上后再次跌破时，系统会重新发送告警。";
            db.update("""
                INSERT INTO alert_deliveries(id,account_id,run_id,channel,recipient,subject,body,status,attempts,
                    next_attempt_at,created_at)
                VALUES (?,?,?,'EMAIL',?,?,?,'PENDING',0,?,?)
                """,java.util.UUID.randomUUID(),null,null,rule.recipient(),subject,body,
                java.time.OffsetDateTime.now(ZoneOffset.UTC),java.time.OffsetDateTime.now(ZoneOffset.UTC));
        }
        db.update("""
            UPDATE finance_balance_alert SET below_threshold=?,last_balance=?,last_observed_at=?,
                last_notified_at=CASE WHEN ? THEN ? ELSE last_notified_at END,updated_at=?
            WHERE source=? AND channel_id=?
            """,below,balance,observedAt,below && inWindow && (entered || reminderDue),now,now,source,channelId);
    }

    public void saveLiandongFee(LiandongFee fee) {
        if (fee.effectiveDate() == null || fee.percent() == null || fee.percent().signum() < 0
            || fee.percent().compareTo(BigDecimal.valueOf(100)) > 0 || fee.percent().scale() > 4)
            throw new IllegalArgumentException("请填写生效账日及 0 至 100 之间的手续费率，最多四位小数");
        String source = client().source();
        try (var lease = locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                db.update("DELETE FROM finance_liandong_fee WHERE source=? AND effective_date=?",source,fee.effectiveDate());
                db.update("INSERT INTO finance_liandong_fee(source,effective_date,percent_rate) VALUES (?,?,?)",
                    source,fee.effectiveDate(),fee.percent());
            });
        }
    }

    public record ChannelPolicy(long channelId, LocalDate effectiveDate, Boolean free, BigDecimal unitsPerYuan,
                               Boolean excludedFromProfit) {
        public ChannelPolicy {
            if (unitsPerYuan == null || Boolean.TRUE.equals(free)) unitsPerYuan = BigDecimal.ONE;
            if (excludedFromProfit == null) excludedFromProfit = false;
        }
        public ChannelPolicy(long channelId, LocalDate effectiveDate, Boolean free, BigDecimal unitsPerYuan) {
            this(channelId, effectiveDate, free, unitsPerYuan, false);
        }
    }

    public void saveChannelPolicy(ChannelPolicy policy) {
        if (policy.unitsPerYuan().signum() <= 0 || policy.unitsPerYuan().scale() > 8 ||
            policy.unitsPerYuan().compareTo(BigDecimal.TEN.pow(12)) >= 0 || policy.channelId() <= 0 || policy.effectiveDate() == null || policy.free() == null ||
            policy.effectiveDate().isBefore(LocalDate.of(2000,1,1))) throw new IllegalArgumentException("渠道计费设置无效");
        String source = client().source();
        try (var lease = locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                db.update("DELETE FROM finance_channel_policy WHERE source=? AND channel_id=? AND effective_date=?",
                    source,policy.channelId(),policy.effectiveDate());
                db.update("INSERT INTO finance_channel_policy(source,channel_id,effective_date,free,units_per_yuan,excluded_from_profit) VALUES (?,?,?,?,?,?)",
                    source,policy.channelId(),policy.effectiveDate(),policy.free(),policy.unitsPerYuan(),policy.excludedFromProfit());
            });
        }
    }

    public void saveRate(DailyRate rate) {
        if (rate.channelId() <= 0 || rate.model() == null || rate.model().isBlank() || rate.model().length() > 512 ||
            rate.effectiveDate() == null || rate.effectiveDate().isBefore(LocalDate.of(2000,1,1)))
            throw new IllegalArgumentException("请填写有效的渠道、模型和生效日期");
        var price = rate.costPerMillionTokens();
            if (price == null || price.signum() < 0 || price.scale() > 8 || price.compareTo(new BigDecimal("1E12")) >= 0)
                throw new IllegalArgumentException("单价必须为非负数，最多支持 8 位小数");
        String source = client().source();
        try (var lease = locks.acquireFinance()) {
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> {
                db.update("DELETE FROM finance_daily_rate WHERE source=? AND channel_id=? AND model=? AND effective_date=?",
                    source,rate.channelId(),rate.model(),rate.effectiveDate());
                db.update("INSERT INTO finance_daily_rate VALUES (?,?,?,?,?)",source,rate.channelId(),rate.model(),
                    rate.effectiveDate(),rate.costPerMillionTokens());
            });
        }
    }

    public void acknowledge(String key) {
        int count = db.update("UPDATE finance_issue SET acknowledged_at=? WHERE source=? AND issue_key=?",
            Instant.now().getEpochSecond(), client().source(), key);
        if (count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到此异常");
    }

    private static <T> Read<T> read(Supplier<List<T>> action) {
        try {
            return new Read<>(action.get(), null);
        } catch (NewApiFinanceClient.ReadFailure | LiandongOrderClient.Failure | RankingRewardReader.Failure e) {
            return new Read<>(List.of(), e.getMessage());
        } catch (RuntimeException e) {
            return new Read<>(List.of(), "数据字段超出预期范围");
        }
    }
}
