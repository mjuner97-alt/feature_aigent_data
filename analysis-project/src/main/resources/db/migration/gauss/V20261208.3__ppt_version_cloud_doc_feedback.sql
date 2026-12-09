ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_cloud_doc_feedback BOOLEAN NOT NULL DEFAULT FALSE;
COMMENT ON COLUMN digital_qa_ppt_material_version.notification_cloud_doc_feedback IS '上传该版本时是否勾选通过云文档反馈';
COMMENT ON COLUMN digital_qa_ppt_department_settings.feedback_url IS '按材料类型和部门设置的云文档反馈地址';
