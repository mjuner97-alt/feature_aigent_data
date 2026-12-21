package com.agentscopea2a.mapper.gauss;

/** 材料分析邮件记录的通知类型，用于入库及列表筛选。 */
public enum PptNotificationType {
    INITIAL_ANALYSIS,
    REANALYSIS,
    NO_FEEDBACK_REQUIRED,
    ASSIGNMENT_CHANGE,
    OVERDUE_REMINDER,
    COMPLETION_REPORT,
    SUPERVISOR_REPORT,
    MANUAL_REPORT,
    UNKNOWN
}
