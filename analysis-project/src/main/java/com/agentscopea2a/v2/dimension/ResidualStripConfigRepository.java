package com.agentscopea2a.v2.dimension;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 残留门通用排除词存储（表 {@code residual_strip_config}，建在 gaussCustomerDataSource），
 * 目前仅一行 {@code config_key='generic_strip_words'}，保存全局排除词 CSV。
 *
 * <p>语义：这些词在残留门 ResidualChecker 检查时无条件视为已消纳（不要求任何维度键
 * 出场），供脚本未配 drillDown/dimension 键时的变体词兜底（如 杭研/杭四）；空列表 =
 * 行为与未配置完全一致。前端维度键字典页第四 Tab 可编辑，保存后立即失效 TTL 快照
 * 生效并跨重启持久化。
 *
 * <p>与 {@link DimensionSignalConfigRepository} 不同，本表读路径在直接路由热路径上
 * （每次 ShapeExtractor.extract 都取剥离词），因此 TTL 快照缓存同
 * {@link DimensionKeyConfigRepository} 模式：失败沿用上次快照。
 */
public class ResidualStripConfigRepository {

    private static final Logger log = LoggerFactory.getLogger(ResidualStripConfigRepository.class);

    public static final String KEY_GENERIC_STRIP_WORDS = "generic_strip_words";

    private final DataSource dataSource;
    private final long cacheTtlMillis;
    private volatile boolean tableEnsured;
    private volatile List<String> cachedWords;
    private volatile long lastLoadAt;

    public ResidualStripConfigRepository(DataSource dataSource, long cacheTtlMillis) {
        this.dataSource = dataSource;
        this.cacheTtlMillis = cacheTtlMillis;
    }

    /** 当前通用排除词列表（TTL 快照；失败沿用上次快照；无行/空 = 空列表）。 */
    public List<String> loadStripWords() {
        List<String> snapshot = cachedWords;
        if (snapshot != null && cacheTtlMillis > 0
                && System.currentTimeMillis() - lastLoadAt < cacheTtlMillis) {
            return snapshot;
        }
        ensureTable();
        List<String> out = new ArrayList<>();
        String sql = "SELECT strip_words FROM residual_strip_config WHERE config_key = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, KEY_GENERIC_STRIP_WORDS);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String v = rs.getString(1);
                    if (v != null && !v.isBlank()) {
                        for (String w : v.split(",")) {
                            String t = w.trim();
                            if (!t.isEmpty()) {
                                out.add(t);
                            }
                        }
                    }
                }
            }
            cachedWords = List.copyOf(out);
            lastLoadAt = System.currentTimeMillis();
            return cachedWords;
        } catch (SQLException e) {
            log.warn("load residual_strip_config failed (keep last snapshot): {}", e.getMessage());
            return snapshot != null ? snapshot : List.of();
        }
    }

    /** 保存排除词 CSV（upsert）并失效快照，成功返回 true。 */
    public boolean saveStripWords(String csv) {
        ensureTable();
        // openGauss '' 视为 NULL, 撞 strip_words NOT NULL 约束; 空 CSV 落单空格哨兵
        // (load 侧 trim+去空 → 等价空列表)
        String stored = (csv == null || csv.isEmpty()) ? " " : csv;
        String upsert = "UPDATE residual_strip_config SET strip_words=?, updated_at=now() "
                + "WHERE config_key=?";
        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(upsert)) {
                ps.setString(1, stored);
                ps.setString(2, KEY_GENERIC_STRIP_WORDS);
                if (ps.executeUpdate() > 0) {
                    invalidateCache();
                    return true;
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO residual_strip_config (config_key, strip_words) VALUES (?, ?)")) {
                ps.setString(1, KEY_GENERIC_STRIP_WORDS);
                ps.setString(2, stored);
                boolean ok = ps.executeUpdate() > 0;
                if (ok) {
                    invalidateCache();
                }
                return ok;
            }
        } catch (SQLException e) {
            log.warn("save residual_strip_config failed: {}", e.getMessage());
            return false;
        }
    }

    /** Drops the TTL snapshot so the next read hits the database. */
    public void invalidateCache() {
        cachedWords = null;
        lastLoadAt = 0;
    }

    private void ensureTable() {
        if (tableEnsured) return;
        synchronized (this) {
            if (tableEnsured) return;
            try (Connection c = dataSource.getConnection()) {
                if (!tableExists(c)) {
                    createTable(c);
                    try (PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO residual_strip_config (config_key, strip_words) VALUES (?, ?)")) {
                        ps.setString(1, KEY_GENERIC_STRIP_WORDS);
                        ps.setString(2, " ");
                        ps.executeUpdate();
                    }
                    log.info("residual_strip_config created with seed row '{}'", KEY_GENERIC_STRIP_WORDS);
                }
                tableEnsured = true;
            } catch (SQLException e) {
                log.warn("residual_strip_config DDL failed (will retry): {}", e.getMessage());
            }
        }
    }

    private boolean tableExists(Connection c) {
        try (Statement st = c.createStatement()) {
            st.execute("SELECT 1 FROM residual_strip_config LIMIT 1");
            return true;
        } catch (SQLException notExists) {
            return false;
        }
    }

    private void createTable(Connection c) throws SQLException {
        String ddl = "CREATE TABLE IF NOT EXISTS residual_strip_config ("
                + "config_key VARCHAR(64) PRIMARY KEY, "
                + "strip_words VARCHAR(2000) NOT NULL, "
                + "updated_at TIMESTAMP NOT NULL DEFAULT now())";
        try (Statement st = c.createStatement()) {
            st.execute(ddl);
        }
    }
}
