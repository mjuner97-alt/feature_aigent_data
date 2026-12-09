ALTER TABLE digital_qa_ppt_material_version ADD COLUMN import_board_handlers JSONB NOT NULL DEFAULT '{}';
COMMENT ON COLUMN digital_qa_ppt_material_version.import_board_handlers IS '上传核对补充的经办人，按该版本的板块和责任部门记录';
