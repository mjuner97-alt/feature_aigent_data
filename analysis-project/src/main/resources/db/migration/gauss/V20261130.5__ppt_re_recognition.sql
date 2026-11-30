-- 在原事项表保存重识别修订号，历史事项默认从 0 开始。
ALTER TABLE digital_qa_ppt_finding ADD COLUMN IF NOT EXISTS recognition_revision INTEGER NOT NULL DEFAULT 0;
COMMENT ON COLUMN digital_qa_ppt_finding.recognition_revision IS '同一材料版本的重识别修订号。事项变更、退出或恢复时递增，用于校验反馈是否基于当前命中结果';
-- 更新原字段的用途说明，覆盖退出状态、命中证据和有序反馈分栏。
COMMENT ON COLUMN digital_qa_ppt_finding.status IS '事项处理状态。NOT_MATCHED 表示重识别后退出当前结果，保留原事项及反馈供历史查看；DELETED 表示人工删除';
COMMENT ON COLUMN digital_qa_ppt_finding.content_fingerprint IS '识别内容指纹。scan: 前缀表示按页面原文片段及命中词计算；manual: 前缀表示人工补录事项';
COMMENT ON COLUMN digital_qa_ppt_finding.source_text IS '事项命中的页面原文片段，多个片段按页面顺序换行保存；历史数据可能只记录第一段';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.handler_feedback IS '经办人分栏说明及截图引用。带版本标记的 JSON 按显示顺序保存反馈栏，兼容旧版按经办人认证号索引的 JSON；NULL 表示旧版共享反馈';
