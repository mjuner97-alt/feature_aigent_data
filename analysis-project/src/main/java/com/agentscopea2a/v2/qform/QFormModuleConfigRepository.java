package com.agentscopea2a.v2.qform;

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
 * qform_module_config 数据访问层（问数方案 §4，gauss ensureTable 口径，
 * 同 iform_form_config / script_routing_metadata 先例——gauss flyway 已关，启动建表）。
 */
@Repository
public class QFormModuleConfigRepository {

    private static final Logger log = LoggerFactory.getLogger(QFormModuleConfigRepository.class);

    private static final String TABLE = "qform_module_config";

    private final DataSource dataSource;

    public QFormModuleConfigRepository(@Qualifier("gaussCommonDataSource") DataSource dataSource) {
        this.dataSource = dataSource;
    }

    void ensureTable() {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                    + "id BIGSERIAL PRIMARY KEY, "
                    + "module_key VARCHAR(64) NOT NULL, "
                    + "title VARCHAR(128) NOT NULL, "
                    + "metric_scripts TEXT NOT NULL, "
                    + "feature_params TEXT NOT NULL DEFAULT '[]', "
                    + "enabled SMALLINT NOT NULL DEFAULT 1, "
                    + "created_by VARCHAR(64), "
                    + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "CONSTRAINT uk_qform_module_config_key UNIQUE (module_key))");
        } catch (SQLException e) {
            log.warn("QFormModuleConfigRepository ensureTable failed: {}", e.getMessage());
        }
    }

    /** 全量列表（含禁用，配置广场用）。 */
    public List<QFormModuleConfig> findAll() {
        ensureTable();
        List<QFormModuleConfig> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT * FROM " + TABLE + " ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(map(rs));
            }
        } catch (SQLException e) {
            log.warn("QFormModuleConfigRepository findAll failed: {}", e.getMessage());
        }
        return out;
    }

    /** 启用模块清单（聊天页「问数表单」入口下拉用）。 */
    public List<QFormModuleConfig> findEnabled() {
        return findAll().stream().filter(cfg -> Integer.valueOf(1).equals(cfg.enabled())).toList();
    }

    public Optional<QFormModuleConfig> findById(Long id) {
        ensureTable();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT * FROM " + TABLE + " WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            log.warn("QFormModuleConfigRepository findById({}) failed: {}", id, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<QFormModuleConfig> findByModuleKey(String moduleKey) {
        ensureTable();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT * FROM " + TABLE + " WHERE module_key = ?")) {
            ps.setString(1, moduleKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            log.warn("QFormModuleConfigRepository findByModuleKey({}) failed: {}", moduleKey, e.getMessage());
            return Optional.empty();
        }
    }

    public QFormModuleConfig insert(QFormModuleConfig config) {
        ensureTable();
        String sql = "INSERT INTO " + TABLE
                + " (module_key, title, metric_scripts, feature_params, enabled, created_by)"
                + " VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, config.moduleKey());
            ps.setString(2, config.title());
            ps.setString(3, config.metricScripts());
            ps.setString(4, config.featureParams() == null ? "[]" : config.featureParams());
            ps.setInt(5, config.enabled() == null ? 1 : config.enabled());
            ps.setString(6, config.createdBy());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return findById(keys.getLong(1)).orElse(config);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("问数模块配置保存失败: " + e.getMessage(), e);
        }
        return config;
    }

    public QFormModuleConfig update(Long id, QFormModuleConfig patch) {
        ensureTable();
        String sql = "UPDATE " + TABLE
                + " SET title = ?, metric_scripts = ?, feature_params = ?, enabled = ? WHERE id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, patch.title());
            ps.setString(2, patch.metricScripts());
            ps.setString(3, patch.featureParams() == null ? "[]" : patch.featureParams());
            ps.setInt(4, patch.enabled() == null ? 1 : patch.enabled());
            ps.setLong(5, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("问数模块配置更新失败: " + e.getMessage(), e);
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
            throw new IllegalStateException("问数模块配置删除失败: " + e.getMessage(), e);
        }
    }

    private static QFormModuleConfig map(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new QFormModuleConfig(
                rs.getLong("id"),
                rs.getString("module_key"),
                rs.getString("title"),
                rs.getString("metric_scripts"),
                rs.getString("feature_params"),
                rs.getInt("enabled"),
                rs.getString("created_by"),
                created == null ? null : created.toString(),
                updated == null ? null : updated.toString());
    }
}
