package com.agentscopea2a.v2.skillManager.dto;
import com.agentscopea2a.v2.skillManager.entity.SkillJobExecution;
import java.time.LocalDateTime;
/** Scalar execution-center row; error text and reports are loaded on demand. */
public record SkillJobExecutionSummaryDto(Long id, Long jobId, String triggerType, String status,
 Boolean mdFileExists, boolean hasError, LocalDateTime createdAt, Integer queueAhead,
 String jobName, String skillName, String createdBy, String createdByName, boolean jobDeleted) {
 /** 将执行行、排队位置及创建人姓名转换为含删除状态的列表摘要。 */
 public static SkillJobExecutionSummaryDto of(SkillJobExecution e,Integer ahead,String name) {
  return new SkillJobExecutionSummaryDto(e.getId(),e.getJobId(),e.getTriggerType(),e.getStatus(),e.getMdFileExists(),
   e.getErrorMsg()!=null&&!e.getErrorMsg().isBlank(),e.getCreatedAt(),ahead,e.getJobName(),e.getSkillName(),e.getCreatedBy(),name,Boolean.TRUE.equals(e.getJobDeleted()));
 }
}
