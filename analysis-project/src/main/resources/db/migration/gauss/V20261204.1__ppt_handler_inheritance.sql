ALTER TABLE digital_qa_ppt_finding ADD COLUMN IF NOT EXISTS recognized_keywords TEXT;
ALTER TABLE digital_qa_ppt_finding ADD COLUMN IF NOT EXISTS handler_override TEXT;

COMMENT ON COLUMN digital_qa_ppt_finding.recognized_keywords IS '识别时命中的完整关键词 JSON 数组，按关键词排序';
COMMENT ON COLUMN digital_qa_ppt_finding.handler_override IS '人工分派或跨版本继承的快照，记录原自动名单和人工选择的名单';
