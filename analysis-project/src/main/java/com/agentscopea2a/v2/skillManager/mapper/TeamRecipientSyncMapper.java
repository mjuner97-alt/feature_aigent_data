package com.agentscopea2a.v2.skillManager.mapper;

import com.agentscopea2a.v2.skillManager.service.TeamRecipientSyncService.Update;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 批量读取同步范围和名单，并仅更新报告参数池的通知人员。 */
@Mapper
public interface TeamRecipientSyncMapper {
    /** 按所选组织和编辑权限分页查任务。query 包含组织、操作者及搜索词，offset 和 limit 限制返回范围。 */
    List<Map<String, Object>> tasks(@Param("q") Map<String, Object> query,
        @Param("offset") long offset, @Param("limit") int limit);

    /** 返回 query 指定任务和组织交集中的全部现有报告对象及名单，供预览校验。 */
    List<Map<String, Object>> targets(@Param("q") Map<String, Object> query);

    /** 按来源配置顺序返回 teamsJson 所选团队的有效人员，保留已配置的空团队。 */
    List<Map<String, Object>> sources(@Param("teamsJson") String teamsJson);

    /** 按任务 ID 顺序锁定 flowIds，返回锁定的任务 ID，与提交批次使用相同的行锁。 */
    List<Long> lockFlows(@Param("ids") List<Long> flowIds);

    /** 写入 updates 指定报告对象的有序名单，返回实际更新的参数行数。 */
    int updateRecipients(@Param("updates") List<Update> updates);
}
