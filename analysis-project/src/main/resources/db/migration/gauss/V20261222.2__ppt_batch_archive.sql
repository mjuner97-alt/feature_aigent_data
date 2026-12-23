ALTER TABLE digital_qa_ppt_material_batch
    ADD COLUMN IF NOT EXISTS archived BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN digital_qa_ppt_material_batch.archived IS '批次是否已归档，归档后所有版本停止自动发送反馈完成邮件，仍允许反馈和手动通知';
