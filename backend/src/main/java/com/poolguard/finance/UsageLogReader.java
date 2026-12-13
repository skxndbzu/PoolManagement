package com.poolguard.finance;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

@Component
final class UsageLogReader {
    private final String url;
    private final String source;
    private final Properties credentials = new Properties();

    UsageLogReader(@Value("${poolguard.finance.logs.jdbc-url:}") String url,
                   @Value("${poolguard.finance.logs.source:}") String source,
                   @Value("${poolguard.finance.logs.username:}") String username,
                   @Value("${poolguard.finance.logs.password:}") String password) {
        this.url = url;
        this.source = source;
        credentials.setProperty("user", username);
        credentials.setProperty("password", password);
        credentials.setProperty("connectTimeout", "5");
        credentials.setProperty("socketTimeout", "45");
    }

    List<NewApiFinanceClient.Usage> usage(NewApiFinanceClient api, long start, long end) {
        if (url.isBlank() || !source.equals(api.source())) return api.usage(start, end);
        try (var connection = DriverManager.getConnection(url, credentials)) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (var query = connection.prepareStatement("""
                SELECT id,user_id,quota,billing,tokens,created_at,channel_id,model_name,is_probe
                FROM poolguard_report.usage_events WHERE created_at BETWEEN ? AND ?
                """)) {
                query.setFetchSize(1000);
                query.setQueryTimeout(40);
                query.setLong(1, start);
                query.setLong(2, end);
                var events = new ArrayList<NewApiFinanceClient.Usage>();
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        events.add(new NewApiFinanceClient.Usage("log:" + rows.getLong(1), rows.getLong(2),
                            rows.getLong(3), rows.getString(4), rows.getLong(5), rows.getLong(6),
                            rows.getLong(7), rows.getString(8), rows.getBoolean(9)));
                    }
                }
                return events;
            }
        } catch (SQLException e) {
            throw new NewApiFinanceClient.ReadFailure("消费日志只读视图读取失败（SQLState " + e.getSQLState() + "）");
        }
    }
}
