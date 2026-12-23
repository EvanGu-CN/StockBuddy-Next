package com.stockbuddy.core;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Validates that the pure V1~V11.1 Flyway scripts are syntactically executable.
 * H2 runs in MySQL compatibility mode; the ngram FULLTEXT variant is replaced by
 * the H2 vendor-specific V3 script (see db/vendor/h2).
 */
class FlywayMigrationTest {

    @Test
    void allMigrationsApplyCleanlyAndCreateExpectedTables() throws Exception {
        String url = "jdbc:h2:mem:flyway_validation;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        MigrateResult result = Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        assertThat(result.migrationsExecuted).isEqualTo(30);

        Set<String> tables = new HashSet<>();
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             ResultSet rs = connection.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                tables.add(rs.getString("TABLE_NAME").toLowerCase());
            }
        }

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             ResultSet rs = connection.createStatement().executeQuery(
                     "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                             + " WHERE LOWER(TABLE_NAME) = 'ai_point_ledger'"
                             + " AND LOWER(COLUMN_NAME) IN ('feature','stock_name','conversation_id','task_id','context_title')")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(5);
        }

        assertThat(tables).contains(
                "users", "stocks", "stock_price_history", "ai_point_accounts", "ai_point_ledger",
                "ai_profiles", "search_profiles", "system_settings",
                "ai_batches", "ai_task_items", "ai_valuations", "research_reports", "ai_outbox_events",
                "rag_documents", "rag_chunks_meta",
                "ai_eval_runs", "ai_eval_cases",
                "fundamental_snapshots", "valuation_snapshots", "ah_pairs",
                "stock_groups", "stock_group_members", "stock_tags", "stock_tag_assignments",
                "user_price_level_settings", "user_trading_space_settings",
                "user_price_ladder_auto_settings", "user_settings",
                "portfolio_cash_accounts", "holdings", "holding_transactions",
                "holding_health_reports", "ai_jobs", "ai_job_steps",
                "alerts", "stock_alert_states", "user_alert_settings",
                "research_report_revisions", "research_report_links",
                "research_conversations", "research_messages",
                "market_index_quotes", "index_valuation_daily",
                "market_breadth_daily", "market_sector_daily", "ai_feedback");
    }

    /**
     * V9 must register the appendix-A ladder parameters with the documented defaults; the Java
     * side falls back to the same numbers when a row is missing, so both must agree.
     */
    @Test
    void ladderDefaultParametersAreRegistered() throws Exception {
        String url = "jdbc:h2:mem:flyway_v9_defaults;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT setting_key, setting_value FROM system_settings ORDER BY setting_key")) {
            java.util.Map<String, String> settings = new java.util.HashMap<>();
            while (rs.next()) {
                settings.put(rs.getString("setting_key"), rs.getString("setting_value"));
            }
            assertThat(settings)
                    .containsEntry("valuation.ladderStaleDays", "90")
                    .containsEntry("valuation.ladderMarginPct", "10")
                    .containsEntry("valuation.ladderMinGapPct", "2")
                    .containsEntry("valuation.ladderMaxSpread", "6")
                    .containsEntry("valuation.uncertaintyExtra.low", "0")
                    .containsEntry("valuation.uncertaintyExtra.medium", "3")
                    .containsEntry("valuation.uncertaintyExtra.high", "5")
                    .containsEntry("valuation.allowHighUncertainty", "1");
        }
    }

    /**
     * V7 does not just add tables: it migrates the legacy single {@code stocks.group_name}
     * into {@code stock_groups} + {@code stock_group_members} and only then drops the column.
     * This test seeds a V6 database to prove the data migration actually runs.
     */
    @Test
    void legacyGroupNameIsMigratedBeforeTheColumnIsDropped() throws Exception {
        String url = "jdbc:h2:mem:flyway_v7_data;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("6"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO users (username, password_hash, role, vip_level)"
                    + " VALUES ('legacy', 'hash', 'USER', 0)");
            statement.execute("INSERT INTO stocks (user_id, name, market, secid, currency, group_name,"
                    + " buy_levels_count, sell_levels_count, buy_price_1, sell_price_1, deleted)"
                    + " VALUES (1, '中国平安', 'A_SHARE', '1.601318', 'CNY', '核心持仓',"
                    + " 4, 3, 55.000, 68.000, 0)");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT name, user_id FROM stock_groups")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("name")).isEqualTo("核心持仓");
                assertThat(rs.getLong("user_id")).isEqualTo(1L);
                assertThat(rs.next()).isFalse();
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM stock_group_members m"
                            + " JOIN stock_groups g ON g.id = m.group_id"
                            + " JOIN stocks s ON s.id = m.stock_id")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                            + " WHERE LOWER(TABLE_NAME) = 'stocks' AND LOWER(COLUMN_NAME) = 'group_name'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    /**
     * V8 swaps the soft-delete unique key for an active-flag one: the backfill must map
     * {@code deleted = 1} to {@code active_flag = NULL}, and any number of tombstones may
     * then coexist for one (user_id, market, secid) while the active row stays unique.
     */
    @Test
    void activeFlagBackfillKeepsActiveUniquenessAndAllowsManyTombstones() throws Exception {
        String url = "jdbc:h2:mem:flyway_v8_active_flag;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("7"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO users (username, password_hash, role, vip_level)"
                    + " VALUES ('v8', 'hash', 'USER', 0)");
            // one active row and one tombstone for the same natural key, as V1's key allowed
            statement.execute("INSERT INTO stocks (user_id, name, market, secid, currency,"
                    + " buy_levels_count, sell_levels_count, buy_price_1, sell_price_1, deleted)"
                    + " VALUES (1, '中国平安', 'A_SHARE', '1.601318', 'CNY', 4, 3, 55.000, 68.000, 0)");
            statement.execute("INSERT INTO stocks (user_id, name, market, secid, currency,"
                    + " buy_levels_count, sell_levels_count, buy_price_1, sell_price_1, deleted)"
                    + " VALUES (1, '中国平安', 'A_SHARE', '1.601318', 'CNY', 4, 3, 50.000, 70.000, 1)");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT deleted, active_flag, deleted_at FROM stocks ORDER BY deleted")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("deleted")).isZero();
                assertThat(rs.getInt("active_flag")).isEqualTo(1);
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("deleted")).isEqualTo(1);
                rs.getObject("active_flag");
                assertThat(rs.wasNull()).isTrue();
                assertThat(rs.getTimestamp("deleted_at")).isNotNull();
                assertThat(rs.next()).isFalse();
            }

            // an extra tombstone for the same key is now legal
            statement.execute("INSERT INTO stocks (user_id, name, market, secid, currency,"
                    + " buy_levels_count, sell_levels_count, deleted, active_flag, deleted_at)"
                    + " VALUES (1, '中国平安', 'A_SHARE', '1.601318', 'CNY', 4, 3, 1, NULL, NOW())");
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM stocks")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }

            // but a second *active* row for the same key still violates the key
            assertThatThrownBy(() -> statement.execute("INSERT INTO stocks (user_id, name, market, secid,"
                    + " currency, buy_levels_count, sell_levels_count, deleted, active_flag)"
                    + " VALUES (1, '中国平安', 'A_SHARE', '1.601318', 'CNY', 4, 3, 0, 1)"))
                    .isInstanceOf(java.sql.SQLException.class);
        }
    }

    /**
     * V13 evolves {@code research_reports} in place: run-specific columns become nullable and
     * every historical row is backfilled with {@code source_type = DEEP_RESEARCH}. An imported
     * report must therefore be insertable without a batch.
     */
    @Test
    void researchReportsAreEvolvedInPlaceWithNullableRunColumns() throws Exception {
        String url = "jdbc:h2:mem:flyway_v13_reports;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("12"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO users (username, password_hash, role, vip_level)"
                    + " VALUES ('v13', 'hash', 'USER', 0)");
            statement.execute("INSERT INTO research_reports (user_id, batch_id, method_type, market,"
                    + " secid, question_text, tool_steps_used, numeric_mismatch, report_markdown,"
                    + " sanitized_html) VALUES (1, 'b-1', 'COMPANY_DEEP', 'A_SHARE', '1.601318',"
                    + " '问题', 3, 0, '# 报告', '<p>报告</p>')");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT source_type, status, deleted, title, current_revision_id"
                            + " FROM research_reports")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("source_type")).isEqualTo("DEEP_RESEARCH");
                assertThat(rs.getString("status")).isEqualTo("ACTIVE");
                assertThat(rs.getInt("deleted")).isZero();
                assertThat(rs.getString("title")).isEqualTo("A_SHARE 1.601318 投研报告");
                rs.getObject("current_revision_id");
                assertThat(rs.wasNull()).isTrue();
            }
            // an IMPORT row needs neither a batch nor a method
            statement.execute("INSERT INTO research_reports (user_id, source_type, title, market,"
                    + " secid, tool_steps_used, numeric_mismatch, report_markdown, sanitized_html)"
                    + " VALUES (1, 'IMPORT', '手工导入', 'A_SHARE', '1.601318', 0, 0, '# 导入', '')");
            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM research_reports WHERE source_type = 'IMPORT'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void demoAlertsAreFlaggedAndArchivedByV25() throws Exception {
        String url = "jdbc:h2:mem:flyway_v25_demo_alerts;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("24"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO alerts (user_id, stock_name, market, secid, category,"
                    + " severity, event_key, title, created_at, read_at) VALUES (1, '中国平安', 'A_SHARE',"
                    + " '1.601318', 'PRICE', 'WARNING', 'demo:price:1', '【示例】中国平安触发买1档位',"
                    + " CURRENT_TIMESTAMP, NULL)");
            statement.execute("INSERT INTO alerts (user_id, stock_name, market, secid, category,"
                    + " severity, event_key, title, created_at, read_at) VALUES (1, '中国平安', 'A_SHARE',"
                    + " '1.601318', 'PRICE', 'WARNING', 'price:1:buy:1:2026-12-22', '中国平安 买1档已触发',"
                    + " CURRENT_TIMESTAMP, NULL)");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT event_key, is_demo, read_at FROM alerts ORDER BY is_demo")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_key")).isEqualTo("price:1:buy:1:2026-12-22");
            assertThat(rs.getInt("is_demo")).isZero();
            rs.getTimestamp("read_at");
            assertThat(rs.wasNull()).isTrue();

            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_key")).isEqualTo("demo:price:1");
            assertThat(rs.getInt("is_demo")).isEqualTo(1);
            assertThat(rs.getTimestamp("read_at")).isNotNull();
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void demoPointLedgerTimelineAndWordingAreRepairedByV27() throws Exception {
        String url = "jdbc:h2:mem:flyway_v27_demo_ledger;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("26"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO users (username, password_hash, role, vip_level)"
                    + " VALUES ('v27', 'hash', 'USER', 0)");
            statement.execute("INSERT INTO ai_point_ledger (user_id, change_points, balance_after, action,"
                    + " idempotency_key, detail, created_at) VALUES (1, 1, 200, 'ITEM_REFUND',"
                    + " 'refund:demo:refusal:1', '【示例数据】证据不足拒答自动幂等退款',"
                    + " '2026-12-18 09:43:54')");
            statement.execute("INSERT INTO ai_point_ledger (user_id, change_points, balance_after, action,"
                    + " idempotency_key, detail, created_at) VALUES (1, 200, 200, 'WEEKLY_GRANT',"
                    + " 'weekly:1:2026-12-18', '首次开通 7 天积分周期', '2026-12-18 11:44:20')");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT action, detail, created_at FROM ai_point_ledger ORDER BY created_at")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("action")).isEqualTo("WEEKLY_GRANT");
            java.sql.Timestamp grantAt = rs.getTimestamp("created_at");

            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("action")).isEqualTo("ITEM_REFUND");
            assertThat(rs.getString("detail")).isEqualTo("【示例数据】证据不足未生成回答，已退回 1 积分");
            assertThat(rs.getString("detail")).doesNotContain("幂等");
            assertThat(rs.getTimestamp("created_at")).isAfter(grantAt);
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void hkEastmoneyFundamentalCurrencyIsRepairedToCny() throws Exception {
        String url = "jdbc:h2:mem:flyway_v24_hk_currency;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .target(MigrationVersion.fromVersion("23"))
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO fundamental_snapshots"
                    + " (market, secid, report_date, report_type, currency, source, fetched_at)"
                    + " VALUES ('HK_STOCK', '116.00700', '2026-09-30', 'Q3', 'HKD', 'EASTMONEY', NOW())");
            statement.execute("INSERT INTO fundamental_snapshots"
                    + " (market, secid, report_date, report_type, currency, source, fetched_at)"
                    + " VALUES ('HK_STOCK', '116.00388', '2026-09-30', 'Q3', 'HKD', 'CUSTOM', NOW())");
            statement.execute("INSERT INTO fundamental_snapshots"
                    + " (market, secid, report_date, report_type, currency, source, fetched_at)"
                    + " VALUES ('A_SHARE', '1.601318', '2026-09-30', 'Q3', 'CNY', 'EASTMONEY', NOW())");
        }

        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration", "classpath:db/vendor/h2")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT secid, source, currency FROM fundamental_snapshots ORDER BY secid")) {
            java.util.Map<String, String> currencies = new java.util.HashMap<>();
            while (rs.next()) {
                currencies.put(rs.getString("secid") + ":" + rs.getString("source"), rs.getString("currency"));
            }
            assertThat(currencies)
                    .containsEntry("116.00700:EASTMONEY", "CNY")
                    .containsEntry("116.00388:CUSTOM", "HKD")
                    .containsEntry("1.601318:EASTMONEY", "CNY");
        }
    }
}
