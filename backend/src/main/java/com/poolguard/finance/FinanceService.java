package com.poolguard.finance;

import com.poolguard.alert.AlertService;
import com.poolguard.service.OperationLock;
import com.poolguard.service.ProjectConnectionService;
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
                          LiandongOrderClient liandong, RankingRewardReader rankingRewards,
                          OperationLock locks, AlertService alerts, @Value("${poolguard.demo:false}") boolean demo,
                          @Value("${poolguard.finance.enabled:true}") boolean automatic,
                          @Value("${poolguard.finance.token:}") String dedicatedToken,
                          @Value("${poolguard.finance.admin-user-id:}") String adminUserId,
                          @Value("${poolguard.finance.balance-alert-quota:500000}") long alertQuota) {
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
                    stableRewardTotals(beforeRewards, rewards), observedAt);
            }
            if (audit.ok()) {
                for (var event : audit.items()) {
                    issue(source, "audit:" + event.key(), "ADMIN_OPERATION", "INFO", event.userId(),
                        "管理员 #" + event.actor() + " 执行 " + event.action() + "，时间 " +
                            Instant.ofEpochSecond(event.at()).atZone(ZONE).toOffsetDateTime(), at, false);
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
            var saved = new HashSet<>(db.queryForList("SELECT order_no FROM finance_liandong_order WHERE source=?",
                String.class, source));
            var existing = orders.items().stream().filter(order -> saved.contains(order.number())).toList();
            db.batchUpdate("""
                UPDATE finance_liandong_order SET created_at=?,paid_at=?,amount_fen=?,upstream_status=?,checked_at=?
                WHERE source=? AND order_no=?
                """, existing, 100, (ps, order) -> {
                    ps.setLong(1, order.createdAt()); ps.setLong(2, order.paidAt()); ps.setLong(3, order.amountFen());
                    ps.setInt(4, order.status()); ps.setLong(5, at); ps.setString(6, source); ps.setString(7, order.number());
                });
            var added = orders.items().stream().filter(order -> !saved.contains(order.number())).toList();
            db.batchUpdate("""
                INSERT INTO finance_liandong_order(source,order_no,created_at,paid_at,amount_fen,upstream_status,checked_at)
                VALUES (?,?,?,?,?,?,?)
                """, added, 100, (ps, order) -> {
                ps.setString(1, source); ps.setString(2, order.number()); ps.setLong(3, order.createdAt());
                ps.setLong(4, order.paidAt()); ps.setLong(5, order.amountFen()); ps.setInt(6, order.status()); ps.setLong(7, at);
            });
            for (var order : orders.items()) {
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
        });
        if (orders.ok()) syncLiandongDetails(source, at, lease);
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
            var usage = read(() -> api.usage(from, end));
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
        var recent = read(() -> api.usage(Math.max(start, end - 900), end));
        lease.assertHeld();
        tx.executeWithoutResult(ignored -> {
            status(source, "RECENT_USAGE", at, recent.problem());
            if (recent.ok()) checkRecentUsage(source, recent.items(), at);
        });
        if (!recent.ok()) return;
        var lastReport = db.queryForObject("SELECT MAX(checked_at) FROM finance_report WHERE source=? AND report_date=?",
            Long.class, source, today);
        if (manual || lastReport == null || at - lastReport >= 900) {
            var daily = end - start <= 900 ? recent : read(() -> api.usage(start, end));
            lease.assertHeld();
            tx.executeWithoutResult(ignored -> saveReport(source, today, at, daily));
        }
    }

    private void saveReport(String source, LocalDate day, long at, Read<NewApiFinanceClient.Usage> usage) {
        long wallet = 0, subscription = 0, unknown = 0;
        for (var event : usage.items()) {
            if ("wallet".equals(event.billing())) wallet = Math.addExact(wallet, event.quota());
            else if ("subscription".equals(event.billing())) subscription = Math.addExact(subscription, event.quota());
            else unknown = Math.addExact(unknown, event.quota());
        }
        db.update("DELETE FROM finance_report WHERE source=? AND report_date=?", source, day);
        db.update("INSERT INTO finance_report VALUES (?,?,?,?,?,?,?,?)", source, day, at,
            usage.ok() ? (long) usage.items().size() : null, usage.ok() ? wallet : null,
            usage.ok() ? subscription : null, usage.ok() ? unknown : null, usage.problem());
    }

    private void checkRecentUsage(String source, List<NewApiFinanceClient.Usage> entries, long at) {
        Map<Long, Long> uncharged = new HashMap<>();
        for (var event : entries) {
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
                             boolean trackRewards, Map<Long, Long> stableRewards, long at) {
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
        // Require two observations of the increase. An intervening known credit suppresses the heuristic.
        for (var wallet : wallets) {
            WalletStamp old = previous.get(wallet.id());
            if (old == null || old.priorAt() == null || old.priorQuota() == null
                || at - old.priorAt() > MAX_SNAPSHOT_GAP || at - old.at() < 120 || at <= old.at()
                || !redemptions.ok() || !topups.ok()) continue;
            Long rankingQuota = rewardTotal(stableRewards, wallet.id());
            if (trackRewards && (rankingQuota == null || old.rankingQuota() == null || old.priorRankingQuota() == null))
                continue;
            long confirmedIncrease = trackRewards
                ? confirmedIncrease(wallet.quota() - rankingQuota, old.quota() - old.rankingQuota(),
                    old.priorQuota() - old.priorRankingQuota())
                : confirmedIncrease(wallet.quota(), old.quota(), old.priorQuota());
            if (confirmedIncrease >= alertQuota
                && creditTimes.getOrDefault(wallet.id(), 0L) < old.priorAt() - CREDIT_GRACE_SECONDS) {
                issue(source, "wallet:" + wallet.id(), "BALANCE_INCREASE", "REVIEW", wallet.id(),
                    "余额连续两次高于此前快照，增加至少 " + confirmedIncrease
                        + (trackRewards ? " quota，已扣除实际排行榜奖励，" : " quota，")
                        + "近期未匹配充值或兑换。请核对其他赠送、返利、人工调整及预扣释放。", at, true);
            }
        }
        db.batchUpdate("""
            UPDATE finance_wallet SET prior_quota=quota, prior_at=observed_at, prior_ranking_quota=ranking_quota,
                quota=?, observed_at=?, ranking_quota=?
            WHERE source=? AND user_id=? AND observed_at<=?
            """, wallets.stream().filter(wallet -> previous.containsKey(wallet.id())).toList(), 200, (ps, wallet) -> {
            ps.setLong(1, wallet.quota()); ps.setLong(2, at); ps.setObject(3, rewardTotal(stableRewards, wallet.id()));
            ps.setString(4, source); ps.setLong(5, wallet.id()); ps.setLong(6, at - 120);
        });
        db.batchUpdate("""
            INSERT INTO finance_wallet(source,user_id,quota,observed_at,ranking_quota) VALUES (?,?,?,?,?)
            """, wallets.stream().filter(wallet -> !previous.containsKey(wallet.id())).toList(), 200, (ps, wallet) -> {
            ps.setString(1, source); ps.setLong(2, wallet.id()); ps.setLong(3, wallet.quota()); ps.setLong(4, at);
            ps.setObject(5, rewardTotal(stableRewards, wallet.id()));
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
            if (recent != null && recent <= 3) alerts.queueFinanceAlert("[PoolGuard] 资金与额度核查",
                (user == null ? "" : "用户 #" + user + " · ") + evidence + "\n详情：PoolGuard → 资金与额度");
        }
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
            SELECT quota_per_unit FROM finance_review WHERE source=? AND quota_per_unit IS NOT NULL
            ORDER BY checked_at DESC LIMIT 1
            """, (rs, n) -> rs.getBigDecimal(1), source).stream().findFirst().orElse(null));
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
        result.put("sales", db.queryForMap("""
            SELECT COUNT(*) AS orders, COALESCE(SUM(s.paid_fen),0) AS paid_fen, SUM(s.refund_fen) AS refund_fen,
                COUNT(s.refund_fen) AS known_refunds,
                CASE WHEN COUNT(*) = COUNT(s.refund_fen) THEN COALESCE(SUM(s.paid_fen - s.refund_fen),0) END AS net_fen,
                COUNT(CASE WHEN EXISTS (SELECT 1 FROM finance_card c WHERE c.source=s.source AND c.order_no=s.order_no) THEN 1 END) AS bound_orders
            FROM finance_sale s WHERE s.source=? AND s.paid_at>=? AND s.paid_at<?
            """, source, from, end));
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
        result.put("issues", db.queryForList("""
            SELECT issue_key,rule,severity,user_id,evidence,opened_at,seen_at,resolved_at,acknowledged_at
            FROM finance_issue WHERE source=?
            """ + filter + " ORDER BY seen_at DESC, issue_key LIMIT 30 OFFSET ?", source, (page - 1) * 30));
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
