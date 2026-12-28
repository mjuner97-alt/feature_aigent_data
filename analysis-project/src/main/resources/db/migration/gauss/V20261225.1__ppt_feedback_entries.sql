-- 复用原有文本列，历史分栏仍可直接读取。
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.handler_feedback IS '经办人有序反馈分栏和截图引用，兼容共享说明及旧分栏。v2 另存每栏条目的来源与独立修订，用于跨稿去重和逐条编辑';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.judgement IS '事项判断，CONFIRMED 确认异常，NON_ANOMALY 调整为非异常，REVIEW 表示继承来源判断冲突待核对';
