ALTER TABLE digital_qa_ppt_department_keyword_handler
    DROP CONSTRAINT digital_qa_ppt_department_keyword_handler_pkey;

ALTER TABLE digital_qa_ppt_department_keyword_handler
    ALTER COLUMN user_id DROP NOT NULL;

ALTER TABLE digital_qa_ppt_department_keyword_handler
    ADD COLUMN material_type_id BIGINT REFERENCES digital_qa_ppt_keyword_config(id);

ALTER TABLE digital_qa_ppt_department_keyword_handler
    ADD CONSTRAINT chk_ppt_keyword_handler_or_type CHECK (
        (user_id IS NOT NULL AND material_type_id IS NULL)
        OR (user_id IS NULL AND material_type_id IS NOT NULL)
    );

ALTER TABLE digital_qa_ppt_department_keyword_handler
    ADD CONSTRAINT uk_ppt_keyword_handler UNIQUE (config_id, user_id);

ALTER TABLE digital_qa_ppt_department_keyword_handler
    ADD CONSTRAINT uk_ppt_keyword_material_type UNIQUE (config_id, material_type_id);

CREATE INDEX idx_ppt_keyword_material_type
    ON digital_qa_ppt_department_keyword_handler(material_type_id);

COMMENT ON TABLE digital_qa_ppt_department_keyword_handler IS '例会材料部门关键词的经办人和适用材料类型关联，每行保存一种关联';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.user_id IS '关键词指定经办人的统一认证号，材料类型关联行为空';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.material_type_id IS '适用材料类型配置主键，经办人关联行为空。关键词没有材料类型关联时适用于全部材料';
