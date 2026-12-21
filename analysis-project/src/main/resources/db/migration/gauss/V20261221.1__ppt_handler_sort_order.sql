ALTER TABLE digital_qa_ppt_finding_handler
    ADD COLUMN IF NOT EXISTS sort_order INTEGER;

COMMENT ON COLUMN digital_qa_ppt_finding_handler.sort_order IS '事项内经办人展示序号，从零开始，未排序人员在末尾按账号排列，不影响反馈权限和完成状态';
