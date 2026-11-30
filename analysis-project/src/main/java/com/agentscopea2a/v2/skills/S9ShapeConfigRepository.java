package com.agentscopea2a.v2.skills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * S-9 合并配置面仓储（表 {@code s9_shape_config}，建在 gaussCustomerDataSource），
 * 照搬 {@link com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository} 的
 * ensureTable + TTL 快照缓存模式（读失败沿用上次快照，热路径上不允许读炸）。
 * 一个 skill × 一个 shape_type 一行（UNIQUE 约束），upsert 语义。
 */
public class S9ShapeConfigRepository {

    private static final Logger log = LoggerFactory.getLogger(S9ShapeConfigRepository.class);

    private static final TypeReference<List<String>> WORD_LIST_TYPE = new TypeReference<>() {};

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final long cacheTtlMillis;
    private volatile boolean tableEnsured;
    private volatile List<S9ShapeConfig> cachedEnabled;
    private volatile long lastLoadAt;

    public S9ShapeConfigRepository(DataSource dataSource, ObjectMapper objectMapper, long cacheTtlMillis) {
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
        this.cacheTtlMillis = cacheTtlMillis;
    }

    /** 启用行（TTL 快照；失败沿用上次快照），供 Router 词表与注入装配共同读取。 */
    public List<S9ShapeConfig> findAllEnabled() {
        List<S9ShapeConfig> snapshot = cachedEnabled;
        if (snapshot != null && cacheTtlMillis > 0
                && System.currentTimeMillis() - lastLoadAt < cacheTtlMillis) {
            return snapshot;
        }
        ensureTable();
        List<S9ShapeConfig> result = new ArrayList<>();
        String sql = "SELECT id, skill_name, shape_type, words, value_param, axis_param, "
                + "supported, enabled, note FROM s9_shape_config WHERE enabled ORDER BY id";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                S9ShapeConfig row = map(rs);
                if (row != null) result.add(row);
            }
            cachedEnabled = List.copyOf(result);
            lastLoadAt = System.currentTimeMillis();
            return cachedEnabled;
        } catch (SQLException e) {
            log.warn("findAllEnabled s9_shape_config failed (keep last snapshot): {}", e.getMessage());
            return snapshot != null ? snapshot : List.copyOf(result);
        }
    }

    /** 管理 API 全量行（含 enabled=false），绕过缓存直接读库。 */
    public List<S9ShapeConfig> findAllForAdmin() {
        ensureTable();
        List<S9ShapeConfig> result = new ArrayList<>();
        String sql = "SELECT id, skill_name, shape_type, words, value_param, axis_param, "
                + "supported, enabled, note FROM s9_shape_config ORDER BY id";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                S9ShapeConfig row = map(rs);
                if (row != null) result.add(row);
            }
        } catch (SQLException e) {
            log.warn("findAllForAdmin s9_shape_config failed: {}", e.getMessage());
        }
        return result;
    }

    /** upsert（一个 skill × 一个 shape_type 一行）：命中 UNIQUE 键更新，否则插入。 */
    public boolean upsert(S9ShapeConfig row) {
        ensureTable();
        String update = "UPDATE s9_shape_config SET words=?, value_param=?, axis_param=?, "
                + "supported=?, enabled=?, note=?, updated_at=now() WHERE skill_name=? AND shape_type=?";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(update)) {
            bind(ps, row);
            ps.setString(7, row.skillName());
            ps.setString(8, row.shapeType());
            if (ps.executeUpdate() > 0) {
                invalidateCache();
                return true;
            }
        } catch (SQLException e) {
            log.warn("upsert(update) s9_shape_config [{}/{}] failed: {}",
                    row.skillName(), row.shapeType(), e.getMessage());
            return false;
        }
        String insert = "INSERT INTO s9_shape_config (skill_name, shape_type, words, value_param, "
                + "axis_param, supported, enabled, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setString(1, row.skillName());
            ps.setString(2, row.shapeType());
            ps.setString(3, serializeWords(row.words()));
            ps.setString(4, row.valueParam());
            ps.setString(5, row.axisParam());
            ps.setBoolean(6, row.supported());
            ps.setBoolean(7, row.enabled());
            ps.setString(8, row.note());
            boolean ok = ps.executeUpdate() > 0;
            if (ok) invalidateCache();
            return ok;
        } catch (SQLException e) {
            log.warn("upsert(insert) s9_shape_config [{}/{}] failed: {}",
                    row.skillName(), row.shapeType(), e.getMessage());
            return false;
        }
    }

    /** 软删：enabled=false。 */
    public boolean setEnabled(long id, boolean enabled) {
        ensureTable();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE s9_shape_config SET enabled=?, updated_at=now() WHERE id=?")) {
            ps.setBoolean(1, enabled);
            ps.setLong(2, id);
            boolean ok = ps.executeUpdate() > 0;
            if (ok) invalidateCache();
            return ok;
        } catch (SQLException e) {
            log.warn("setEnabled s9_shape_config id={} failed: {}", id, e.getMessage());
            return false;
        }
    }

    /** Drops the TTL snapshot so the next read hits the database. */
    public void invalidateCache() {
        cachedEnabled = null;
        lastLoadAt = 0;
    }

    private void bind(PreparedStatement ps, S9ShapeConfig row) throws SQLException {
        ps.setString(1, serializeWords(row.words()));
        ps.setString(2, row.valueParam());
        ps.setString(3, row.axisParam());
        ps.setBoolean(4, row.supported());
        ps.setBoolean(5, row.enabled());
        ps.setString(6, row.note());
    }

    private String serializeWords(List<String> words) {
        if (words == null || words.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(words);
        } catch (Exception e) {
            throw new IllegalArgumentException("S9WordsInvalid: " + e.getMessage(), e);
        }
    }

    private S9ShapeConfig map(ResultSet rs) throws SQLException {
        return new S9ShapeConfig(
                rs.getLong("id"), rs.getString("skill_name"), rs.getString("shape_type"),
                parseWords(rs.getString("words")), rs.getString("value_param"),
                rs.getString("axis_param"), rs.getBoolean("supported"),
                rs.getBoolean("enabled"), rs.getString("note"));
    }

    private List<String> parseWords(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(json, WORD_LIST_TYPE);
            return parsed == null ? List.of()
                    : parsed.stream().filter(w -> w != null && !w.isBlank()).toList();
        } catch (Exception e) {
            log.warn("Invalid s9_shape_config.words JSON: {}", e.getMessage());
            return List.of();
        }
    }

    private void ensureTable() {
        if (tableEnsured) return;
        synchronized (this) {
            if (tableEnsured) return;
            try (Connection c = dataSource.getConnection()) {
                if (!tableExists(c)) {
                    createTable(c);
                }
                tableEnsured = true;
            } catch (SQLException e) {
                log.warn("s9_shape_config DDL failed (will retry): {}", e.getMessage());
            }
        }
    }

    /** 通过探测查询判存，避免依赖 openGauss 的 information_schema 方言差异。 */
    private boolean tableExists(Connection c) {
        try (Statement st = c.createStatement()) {
            st.execute("SELECT 1 FROM s9_shape_config LIMIT 1");
            return true;
        } catch (SQLException notExists) {
            return false;
        }
    }

    private void createTable(Connection c) throws SQLException {
        String ddl = "CREATE TABLE IF NOT EXISTS s9_shape_config ("
                + "id BIGSERIAL PRIMARY KEY, "
                + "skill_name VARCHAR(128) NOT NULL, "
                + "shape_type VARCHAR(32) NOT NULL, "
                + "words TEXT, "
                + "value_param VARCHAR(64), "
                + "axis_param VARCHAR(64), "
                + "supported BOOLEAN NOT NULL DEFAULT TRUE, "
                + "enabled BOOLEAN NOT NULL DEFAULT TRUE, "
                + "note VARCHAR(255), "
                + "created_at TIMESTAMP NOT NULL DEFAULT now(), "
                + "updated_at TIMESTAMP NOT NULL DEFAULT now(), "
                + "UNIQUE(skill_name, shape_type))";
        try (Statement st = c.createStatement()) {
            st.execute(ddl);
        }
        log.info("s9_shape_config created (S-9 合并配置面, 拍板 C1)");
    }
}
