ALTER TABLE digital_qa_ppt_department_settings ADD COLUMN feedback_url VARCHAR(1024);
COMMENT ON COLUMN digital_qa_ppt_department_settings.feedback_url IS '按材料类型和部门设置的通知反馈地址';
