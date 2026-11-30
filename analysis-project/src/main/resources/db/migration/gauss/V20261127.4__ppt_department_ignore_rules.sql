ALTER TABLE digital_qa_ppt_material_ignore_rule ALTER COLUMN material_type DROP NOT NULL;

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD COLUMN department VARCHAR(512);

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD CONSTRAINT chk_ppt_ignore_rule_owner CHECK (
    (material_type IS NOT NULL AND department IS NULL)
    OR (material_type IS NULL AND department IS NOT NULL)
);

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD CONSTRAINT uq_ppt_department_ignore_rule
    UNIQUE (department, rule_type, rule_value, rule_scope);

COMMENT ON TABLE digital_qa_ppt_material_ignore_rule IS '例会材料类型或部门对应的页面和章节忽略规则';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.material_type IS '关联的材料类型名称，部门忽略规则为空';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.department IS '关联的部门名称，仅对该部门应用规则，材料类型忽略规则为空';
