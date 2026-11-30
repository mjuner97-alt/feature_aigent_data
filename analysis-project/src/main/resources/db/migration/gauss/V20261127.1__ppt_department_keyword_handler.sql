CREATE TABLE digital_qa_ppt_department_keyword_handler (
    config_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id) ON DELETE CASCADE,
    user_id VARCHAR(128) NOT NULL,
    PRIMARY KEY (config_id, user_id)
);

COMMENT ON TABLE digital_qa_ppt_department_keyword_handler IS '例会材料部门关键词与指定经办人的关联，适用于所有标题';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.config_id IS '部门关键词配置主键，对应关键词及目标部门';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.user_id IS '关键词指定经办人的统一认证号';
