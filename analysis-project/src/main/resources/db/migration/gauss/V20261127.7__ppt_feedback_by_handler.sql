ALTER TABLE digital_qa_ppt_finding_feedback ADD COLUMN IF NOT EXISTS handler_feedback TEXT;
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.handler_feedback IS '该次反馈修订的经办人分栏说明及截图引用，按经办人认证号索引；空键用于未分派事项，NULL 表示历史共享反馈';
