-- 每版只保留最后一次成功导入，复用版本主键和整版更新事务。
ALTER TABLE digital_qa_ppt_material_version
    ADD COLUMN detail_file_name text,
    ADD COLUMN detail_file_path text,
    ADD COLUMN detail_content text,
    ADD COLUMN detail_revision bigint DEFAULT 0 NOT NULL,
    ADD COLUMN detail_uploaded_by text,
    ADD COLUMN detail_uploaded_at timestamp;
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_file_name IS '供管理人员下载的最近成功导入的 Excel 原名';
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_file_path IS '材料目录下版本专属的明细原表相对路径';
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_content IS '按确认页和部门分组的只读明细 JSON，保留原行号与正文';
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_revision IS '整版替换时防止并发覆盖的修订号，未上传为零';
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_uploaded_by IS '最近一次成功导入明细的管理账号';
COMMENT ON COLUMN digital_qa_ppt_material_version.detail_uploaded_at IS '最近一次明细替换成功时间';
