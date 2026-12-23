-- 默认开启以保留已有部门的发送行为，仍受材料类型通知设置限制。
ALTER TABLE digital_qa_ppt_department_settings
    ADD COLUMN IF NOT EXISTS supervisor_notification BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN digital_qa_ppt_department_settings.supervisor_notification IS '该材料类型下本部门是否接收材料分解后的组织督办邮件，不影响其他通知或督办权限';
