ALTER TABLE skill_flow ADD COLUMN notify_schedule_rules VARCHAR(256);

COMMENT ON COLUMN skill_flow.notify_schedule_rules IS '长任务自动执行成功后的邮件通知星期，空值表示在所有自动执行日通知';

UPDATE skill_flow
SET notify_schedule_rules = schedule_rules
WHERE length(trim(schedule_rules)) > 0;

ALTER TABLE skill_flow_execution ADD COLUMN skip_automatic_report_email BOOLEAN;

COMMENT ON COLUMN skill_flow_execution.skip_automatic_report_email IS '创建执行时根据自动邮件通知规则记录是否跳过成功报告邮件，空值按原有通知开关处理';
