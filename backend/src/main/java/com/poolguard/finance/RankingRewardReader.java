package com.poolguard.finance;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

@Component
final class RankingRewardReader {
    private final String url;
    private final String source;
    private final Properties credentials = new Properties();

    RankingRewardReader(@Value("${poolguard.finance.ranking.jdbc-url:}") String url,
                        @Value("${poolguard.finance.ranking.source:}") String source,
                        @Value("${poolguard.finance.ranking.username:}") String username,
                        @Value("${poolguard.finance.ranking.password:}") String password) {
        this.url = url;
        this.source = source;
        credentials.setProperty("user", username);
        credentials.setProperty("password", password);
        credentials.setProperty("connectTimeout", "5");
        credentials.setProperty("socketTimeout", "10");
    }

    boolean configuredFor(String source) { return !url.isBlank() && this.source.equals(source); }

    List<Reward> read() {
        var awards = new ArrayList<Reward>();
        try (var connection = DriverManager.getConnection(url, credentials)) {
            connection.setReadOnly(true);
            try (var query = connection.prepareStatement("""
                SELECT ranking_date, user_id, position, awarded_quota, awarded_at
                FROM poolguard_report.ranking_rewards
                """)) {
                query.setQueryTimeout(5);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        awards.add(new Reward(rows.getObject(1, LocalDate.class), rows.getLong(2),
                            rows.getInt(3), rows.getLong(4), rows.getLong(5)));
                    }
                }
            }
        } catch (SQLException e) {
            throw new Failure();
        }
        return awards;
    }

    record Reward(LocalDate day, long userId, int position, long quota, long awardedAt) {}

    static final class Failure extends RuntimeException {
        Failure() { super("无法读取 New API 排行榜实际奖励记录"); }
    }
}
