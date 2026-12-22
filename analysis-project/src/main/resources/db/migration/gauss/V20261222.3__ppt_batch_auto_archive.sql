-- 归档仍复用批次状态，保存截止时间以支持索引扫描和手动取消后的豁免。
ALTER TABLE digital_qa_ppt_material_batch ADD COLUMN IF NOT EXISTS auto_archive_at TIMESTAMP;
COMMENT ON COLUMN digital_qa_ppt_material_batch.auto_archive_at IS '最新稿上传后满120小时的北京时间，超过此时间自动归档。空值表示未上传或由人工控制归档';
COMMENT ON COLUMN digital_qa_ppt_material_batch.archived IS '批次是否已手动或自动归档，归档后停止所有版本的自动反馈完成邮件，仍允许反馈和手动通知';

-- 仅首次升级回填历史稿件，保留已手动归档的批次。后续手动取消归档会清空期限，不应重复回填。
UPDATE digital_qa_ppt_material_batch b
SET auto_archive_at = (
    SELECT MAX(v.uploaded_at) + INTERVAL '120' HOUR
    FROM digital_qa_ppt_material_version v WHERE v.batch_id = b.id
)
WHERE b.archived = FALSE AND b.auto_archive_at IS NULL;

CREATE INDEX IF NOT EXISTS digital_qa_ppt_idx_batch_archive_due
    ON digital_qa_ppt_material_batch (archived, auto_archive_at, id);
