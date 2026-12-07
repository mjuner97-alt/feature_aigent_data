ALTER TABLE digital_qa_ppt_finding_handler
    ADD COLUMN IF NOT EXISTS feedback_completed_at TIMESTAMP;

COMMENT ON COLUMN digital_qa_ppt_finding_handler.feedback_completed_at IS '经办人首次完成本稿事项反馈的记录时间，空值表示尚未登记完成';
