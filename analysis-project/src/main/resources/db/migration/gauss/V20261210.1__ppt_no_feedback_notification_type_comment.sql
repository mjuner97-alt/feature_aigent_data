-- 无事项部门的邮件使用独立类型，便于排队、去重及筛选通知记录。
COMMENT ON COLUMN digital_qa_ppt_mail_record.notification_type IS
    '材料通知类型：INITIAL_ANALYSIS 首次分析，REANALYSIS 重新分析，NO_FEEDBACK_REQUIRED 无需反馈，ASSIGNMENT_CHANGE 经办人调整，OVERDUE_REMINDER 逾期催复，COMPLETION_REPORT 自动完成报告，SUPERVISOR_REPORT 组织督办，MANUAL_REPORT 手动发送报告，UNKNOWN 未识别';
