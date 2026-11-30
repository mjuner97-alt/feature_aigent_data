package com.agentscopea2a.v2.skills;

import com.agentscopea2a.v2.toolrouting.ToolRoutingTagType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkillRoutingMetadataRepositoryTest {

    @Test
    void upsertUsesOpenGaussDuplicateKeySyntaxAndPersistsHierarchyFields() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        SkillRoutingMetadataRepository repository = new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        markSchemaReady(repository);

        repository.upsert(new SkillRoutingMetadata("q2_skill", "summary", List.of("q2"), List.of("质量管理"),
                List.of("QI卡口"), "admin", true, null));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("ON DUPLICATE KEY UPDATE"));
        assertTrue(sql.getValue().contains("topic_tags"));
        assertTrue(sql.getValue().contains("maintainer"));
        assertTrue(sql.getValue().contains("VALUES(short_summary)"));
        assertFalse(sql.getValue().contains("ON CONFLICT"));
        assertFalse(sql.getValue().contains("metric_tags"));
        assertFalse(sql.getValue().contains("priority"));
    }

    @Test
    void findAllCachesWithinTtlAndFindActiveFiltersInactive() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("skill_name")).thenReturn("active_skill", "disabled_skill");
        when(rs.getString("short_summary")).thenReturn("s", "s");
        when(rs.getString("keywords")).thenReturn("[]", "[]");
        when(rs.getString("domain_tags")).thenReturn("[]", "[]");
        when(rs.getString("topic_tags")).thenReturn("[]", "[]");
        when(rs.getString("creator")).thenReturn("", "");
        when(rs.getBoolean("active")).thenReturn(true, false);

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper(), 60_000L);
        markSchemaReady(repository);

        assertEquals(2, repository.findAll().size());
        assertEquals(List.of("active_skill"), repository.findActive().stream()
                .map(SkillRoutingMetadata::skillName).toList());

        // Second read inside the TTL window must not touch the database again.
        assertEquals(2, repository.findAll().size());
        verify(dataSource, times(1)).getConnection();
    }

    @Test
    void upsertInvalidatesCache() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        when(statement.executeUpdate()).thenReturn(1);

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper(), 60_000L);
        markSchemaReady(repository);

        assertTrue(repository.findAll().isEmpty());
        repository.upsert(new SkillRoutingMetadata("q2_skill", "summary", List.of(), List.of(),
                List.of(), "", true, null));

        // Cache invalidated -> next read goes back to the database
        // (initial findAll + upsert itself + post-upsert findAll).
        assertTrue(repository.findAll().isEmpty());
        verify(dataSource, times(3)).getConnection();
    }

    @Test
    void upsertValidatesDomainAndTopicTagsAgainstSkillDictionaryWhenConfigured() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        SkillRoutingTagDictionary dictionary = mock(SkillRoutingTagDictionary.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper(), 0L, dictionary);
        markSchemaReady(repository);

        repository.upsert(new SkillRoutingMetadata("q2_skill", "summary", List.of(), List.of("质量管理"),
                List.of("QI卡口"), "admin", true, null));

        verify(dictionary).validateEnabled(ToolRoutingTagType.DOMAIN, List.of("质量管理"));
        verify(dictionary).validateEnabled(ToolRoutingTagType.TOPIC, List.of("QI卡口"));
    }

    @Test
    void listSearchesCreatorAndSupportsMineFilter() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        SkillRoutingMetadataRepository repository = new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        markSchemaReady(repository);

        repository.findAllWithSkillManage("alice", null, true, "alice", 20, 0);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("x.owner_user_id"));
        assertTrue(sql.getValue().contains("AS creator"));
        assertTrue(sql.getValue().contains("LIKE ?"));
        assertTrue(sql.getValue().contains(" = ?"));
    }

    @Test
    void creatorDefaultsToCommonForBuiltinWithoutGalleryOwner() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        SkillRoutingMetadataRepository repository = new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());

        assertEquals("通用", repository.creatorForSkill("builtin_skill"));
    }

    @Test
    void upsertPersistsScriptIdAndParamMappingColumns() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        SkillRoutingMetadataRepository repository = new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        markSchemaReady(repository);

        repository.upsert(new SkillRoutingMetadata("q2_skill", "summary", List.of(), List.of(),
                List.of(), "admin", true, null, List.of(), List.of(), List.of(),
                "q2_1_metrics_by_dept_version", "{\"dept\":\"deptName\",\"version\":\"versionPlan\"}"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("script_id"));
        assertTrue(sql.getValue().contains("param_mapping"));
        assertTrue(sql.getValue().contains("script_id=VALUES(script_id)"));
        assertTrue(sql.getValue().contains("param_mapping=VALUES(param_mapping)"));
        verify(statement).setString(11, "q2_1_metrics_by_dept_version");
        verify(statement).setString(12, "{\"dept\":\"deptName\",\"version\":\"versionPlan\"}");
    }

    @Test
    void findAllReadsScriptIdAndParamMappingWithBlankNormalization() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("skill_name")).thenReturn("with_script", "blank_script");
        when(rs.getString("short_summary")).thenReturn("s", "s");
        when(rs.getString("keywords")).thenReturn("[]", "[]");
        when(rs.getString("domain_tags")).thenReturn("[]", "[]");
        when(rs.getString("topic_tags")).thenReturn("[]", "[]");
        when(rs.getString("creator")).thenReturn("", "");
        when(rs.getBoolean("active")).thenReturn(true, true);
        when(rs.getString("script_id")).thenReturn("script_a", "  ");
        when(rs.getString("param_mapping")).thenReturn("{\"dept\":\"deptName\"}", "");

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper(), 60_000L);
        markSchemaReady(repository);

        List<SkillRoutingMetadata> all = repository.findAll();
        assertEquals(2, all.size());
        assertEquals("script_a", all.get(0).scriptId());
        assertEquals("{\"dept\":\"deptName\"}", all.get(0).paramMapping());
        assertNull(all.get(1).scriptId());
        assertNull(all.get(1).paramMapping());
    }

    @Test
    void ensureTableAddsDirectExecColumns() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);
        when(statement.executeUpdate()).thenReturn(1);

        SkillRoutingMetadataRepository repository = new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        repository.findAll();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, Mockito.atLeast(2)).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(v -> v.contains("script_id VARCHAR(128)")));
        assertTrue(sql.getAllValues().stream().anyMatch(v -> v.contains("param_mapping TEXT")));
    }

    @Test
    void findAllFallsBackToLastCompleteSnapshotOnSQLException() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs)
                .thenThrow(new java.sql.SQLException("connection has been closed"));
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("skill_name")).thenReturn("skill_a", "skill_b");
        when(rs.getString("short_summary")).thenReturn("s", "s");
        when(rs.getString("keywords")).thenReturn("[]", "[]");
        when(rs.getString("domain_tags")).thenReturn("[]", "[]");
        when(rs.getString("topic_tags")).thenReturn("[]", "[]");
        when(rs.getString("creator")).thenReturn("", "");
        when(rs.getBoolean("active")).thenReturn(true, true);

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        markSchemaReady(repository);

        assertEquals(2, repository.findAll().size());

        // 抖动窗口内刷新失败: 半量/空读取不能当新基线, 回退最近完整快照 (挂账③)。
        List<SkillRoutingMetadata> fallback = repository.findAll();
        assertEquals(2, fallback.size());
        assertEquals(List.of("skill_a", "skill_b"),
                fallback.stream().map(SkillRoutingMetadata::skillName).toList());

        // 失败不推进 cachedAt, 快照未毒化: 恢复后能拿到真实新数据。
        // 重打桩必须用 doReturn: when() 形式会先触发旧的 thenThrow 桩。
        Mockito.doReturn(rs).when(statement).executeQuery();
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("skill_name")).thenReturn("skill_a");
        when(rs.getBoolean("active")).thenReturn(true);
        assertEquals(List.of("skill_a"),
                repository.findAll().stream().map(SkillRoutingMetadata::skillName).toList());
    }

    @Test
    void findAllWithoutSnapshotReturnsPartialReadOnSQLException() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenThrow(new java.sql.SQLException("boom"));
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("skill_name")).thenReturn("skill_a", "skill_b");
        when(rs.getString("short_summary")).thenReturn("s", "s");
        when(rs.getString("keywords")).thenReturn("[]", "[]");
        when(rs.getString("domain_tags")).thenReturn("[]", "[]");
        when(rs.getString("topic_tags")).thenReturn("[]", "[]");
        when(rs.getString("creator")).thenReturn("", "");
        when(rs.getBoolean("active")).thenReturn(true, true);

        SkillRoutingMetadataRepository repository =
                new SkillRoutingMetadataRepository(dataSource, new ObjectMapper());
        markSchemaReady(repository);

        // 无快照可回退时保持原行为 (executeQuery 直接抛, 此处读到 0 行)。
        assertTrue(repository.findAll().isEmpty());
    }

    private static void markSchemaReady(SkillRoutingMetadataRepository repository) throws Exception {
        Field field = SkillRoutingMetadataRepository.class.getDeclaredField("tableEnsured");
        field.setAccessible(true);
        field.setBoolean(repository, true);
    }
}
