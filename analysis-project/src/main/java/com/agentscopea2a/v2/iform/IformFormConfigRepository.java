package com.agentscopea2a.v2.iform;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * iform_form_config 数据访问层（iform 弹窗表单方案 §4，gauss ensureTable 口径，
 * 同 script_routing_metadata 先例——gauss flyway 已关，启动建表）。
 */
@Repository
public class IformFormConfigRepository {

    private static final Logger log = LoggerFactory.getLogger(IformFormConfigRepository.class);

    private static final String TABLE = "iform_form_config";

    /** join script_registry 取列表展示名（不落库）。 */
    private static final String SELECT_SQL =
            "SELECT f.id, f.script_id, f.title, f.form_schema, f.enabled, f.created_by, "
                    + "f.created_at, f.updated_at, s.name AS script_name, s.description AS script_desc "
                    + "FROM " + TABLE + " f "
                    + "LEFT JOIN script_registry s ON s.script_id = f.script_id";

    private final DataSource dataSource;

    public IformFormConfigRepository(@Qualifier("gaussCommonDataSource") DataSource dataSource) {
        this.dataSource = dataSource;
    }

    void ensureTable() {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "id BIGSERIAL PRIMARY KEY, "
                    + "script_id VARCHAR(128) NOT NULL, "
                    + "title VARCHAR(256) NOT NULL, "
                    + "form_schema TEXT NOT NULL, "
                    + "enabled SMALLINT NOT NULL DEFAULT 1, "
                    + "created_by VARCHAR(64), "
                    + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "CONSTRAINT uk_iform_form_config_script_id UNIQUE (script_id))");
        } catch (SQLException e) {
            log.warn("IformFormConfigRepository ensureTable failed: {}", e.getMessage());
        }
    }

    /** 全量列表（含禁用，配置广场用）。 */
    public List<IformFormConfig> findAll() {
        ensureTable();
        List<IformFormConfig> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT_SQL + " ORDER BY f.id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(map(rs));
            }
        } catch (SQLException e) {
            log.warn("IformFormConfigRepository findAll failed: {}", e.getMessage());
        }
        return out;
    }

    /** 启用配置清单（聊天页「分析表单」入口下拉用）。 */
    public List<IformFormConfig> findEnabled() {
        return findAll().stream().filter(cfg -> Integer.valueOf(1).equals(cfg.enabled())).toList();
    }

    public Optional<IformFormConfig> findById(Long id) {
        ensureTable();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT_SQL + " WHERE f.id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            log.warn("IformFormConfigRepository findById({}) failed: {}", id, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<IformFormConfig> findByScriptId(String scriptId) {
        ensureTable();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(SELECT_SQL + " WHERE f.script_id = ?")) {
            ps.setString(1, scriptId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            log.warn("IformFormConfigRepository findByScriptId({}) failed: {}", scriptId, e.getMessage());
            return Optional.empty();
        }
    }

    public IformFormConfig insert(IformFormConfig config) {
        ensureTable();
        String sql = "INSERT INTO " + TABLE
                + " (script_id, title, form_schema, enabled, created_by) VALUES (?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, config.scriptId());
            ps.setString(2, config.title());
            ps.setString(3, config.formSchema());
            ps.setInt(4, config.enabled() == null ? 1 : config.enabled());
            ps.setString(5, config.createdBy());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return findById(keys.getLong(1)).orElse(config);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("iform 配置保存失败: " + e.getMessage(), e);
        }
        return config;
    }

    public IformFormConfig update(Long id, IformFormConfig patch) {
        ensureTable();
        String sql = "UPDATE " + TABLE + " SET title = ?, form_schema = ?, enabled = ? WHERE id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, patch.title());
            ps.setString(2, patch.formSchema());
            ps.setInt(3, patch.enabled() == null ? 1 : patch.enabled());
            ps.setLong(4, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("iform 配置更新失败: " + e.getMessage(), e);
        }
        return findById(id).orElse(patch);
    }

    public boolean deleteById(Long id) {
        ensureTable();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("DELETE FROM " + TABLE + " WHERE id = ?")) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("iform 配置删除失败: " + e.getMessage(), e);
        }
    }

    private static IformFormConfig map(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new IformFormConfig(
                rs.getLong("id"),
                rs.getString("script_id"),
                rs.getString("title"),
                rs.getString("form_schema"),
                rs.getInt("enabled"),
                rs.getString("created_by"),
                created == null ? null : created.toString(),
                updated == null ? null : updated.toString(),
                rs.getString("script_name"),
                rs.getString("script_desc"));
    }
}
