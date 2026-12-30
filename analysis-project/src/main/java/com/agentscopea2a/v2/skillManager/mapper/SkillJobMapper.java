/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.skillManager.mapper;

import com.agentscopea2a.v2.skillManager.entity.SkillJob;
import com.agentscopea2a.v2.skillManager.entity.SkillJobExecution;
import com.agentscopea2a.v2.skillManager.entity.SkillJobNotification;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * SkillJob MyBatis Mapper，操作 skill_job 和 skill_job_execution 两张表。
 */
@Mapper
public interface SkillJobMapper {

    // ---- skill_job ----

    void insertSkillJob(SkillJob job);

    SkillJob selectJobById(@Param("id") Long id);

    /** 按任务 ID 查询历史执行的原任务名称及创建人账号，包含已删除任务，不存在时返回 null。 */
    SkillJob selectExecutionJob(@Param("id") Long id);

    SkillJob selectJobByName(@Param("name") String name);

    List<SkillJob> selectJobList(@Param("enabled") Boolean enabled,
                                @Param("keyword") String keyword,
                                @Param("createdBy") String createdBy);

    List<SkillJob> selectJobPage(@Param("enabled") Boolean enabled, @Param("keyword") String keyword,
            @Param("createdBy") String createdBy, @Param("limit") int limit, @Param("offset") long offset);
    long countJobs(@Param("enabled") Boolean enabled, @Param("keyword") String keyword, @Param("createdBy") String createdBy);
    List<SkillJobExecution> selectExecutionCenterPage(@Param("status") String status, @Param("createdBy") String createdBy,
            @Param("limit") int limit, @Param("offset") long offset);
    long countExecutionCenter(@Param("status") String status, @Param("createdBy") String createdBy);
    List<SkillJobExecution> selectInflightQueue();

    void updateJobById(SkillJob job);

    /** 按任务 ID 标记删除并停止调度，保留执行记录所需的关联，无返回值。 */
    void deleteJobById(@Param("id") Long id);

    /** 查询某依赖指标下启用的 job（供 triggerByMetric） */
    List<SkillJob> selectEnabledJobsByMetricId(@Param("metricId") Long metricId);

    Long lockJobForMetric(@Param("jobId") Long jobId);

    boolean hasMetricExecutionOnDate(@Param("jobId") Long jobId, @Param("dataDate") java.time.LocalDate dataDate);

    // ---- skill_job_execution ----

    void insertExecution(SkillJobExecution exec);

    SkillJobExecution selectExecutionById(@Param("id") Long id);

    List<SkillJobExecution> selectExecutionsByJobId(
            @Param("jobId") Long jobId,
            @Param("status") String status);

    /** 查询所有进行中的执行记录(PENDING/RUNNING)，按 id 升序，供排队位置"前面还有N个"计算 */
    List<SkillJobExecution> selectInflightExecutions();

    List<SkillJobExecution> selectExecutionCenter(@Param("status") String status,
                                                   @Param("createdBy") String createdBy);

    void updateExecutionStatus(SkillJobExecution exec);

    /** Reset an existing failed execution for a manual retry. */
    void resetExecutionForRetry(@Param("id") Long id, @Param("triggerType") String triggerType,
                                @Param("status") String status, @Param("startedAt") java.time.LocalDateTime startedAt);

    /** 删除执行记录（触发被拒时清理刚插入的 PENDING，避免孤儿记录） */
    void deleteExecutionById(@Param("id") Long id);

    /** 查询当天因应用重启中断、需要重新排队的执行记录。 */
    List<SkillJobExecution> selectTodayInterruptedExecutions();

    /** 将当天因应用重启中断的执行记录恢复为 PENDING。 */
    int recoverTodayInterruptedExecutions();

    // ---- skill_job_notification ----

    void insertNotification(SkillJobNotification notification);

    List<SkillJobNotification> selectNotificationsByExecutionId(@Param("executionId") Long executionId);

    List<SkillJobNotification> selectNotificationSummaries(@Param("executionIds") List<Long> executionIds);

    void markNotificationSending(@Param("id") Long id, @Param("startedAt") java.time.LocalDateTime startedAt);

    void completeNotification(@Param("id") Long id, @Param("status") String status,
                              @Param("errorMsg") String errorMsg,
                              @Param("completedAt") java.time.LocalDateTime completedAt);
}
