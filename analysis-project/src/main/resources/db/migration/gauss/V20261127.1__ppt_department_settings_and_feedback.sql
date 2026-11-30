-- 部门关键词可分别关联经办人和适用材料类型。
CREATE TABLE digital_qa_ppt_department_keyword_handler (
    config_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id) ON DELETE CASCADE,
    user_id VARCHAR(128),
    material_type_id BIGINT REFERENCES digital_qa_ppt_keyword_config(id),
    CONSTRAINT chk_ppt_keyword_handler_or_type CHECK (
        (user_id IS NOT NULL AND material_type_id IS NULL)
        OR (user_id IS NULL AND material_type_id IS NOT NULL)
    ),
    CONSTRAINT uk_ppt_keyword_handler UNIQUE (config_id, user_id),
    CONSTRAINT uk_ppt_keyword_material_type UNIQUE (config_id, material_type_id)
);

CREATE INDEX idx_ppt_keyword_material_type
    ON digital_qa_ppt_department_keyword_handler(material_type_id);

COMMENT ON TABLE digital_qa_ppt_department_keyword_handler IS '例会材料部门关键词的经办人和适用材料类型关联，每行保存一种关联';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.config_id IS '部门关键词配置主键，对应关键词及目标部门';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.user_id IS '关键词指定经办人的统一认证号，材料类型关联行为空';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.material_type_id IS '适用材料类型配置主键，经办人关联行为空。部门关键词按显式关联的材料类型参与识别';

INSERT INTO digital_qa_ppt_department_keyword_handler (config_id, material_type_id)
SELECT keyword.id, material.id
FROM digital_qa_ppt_keyword_config keyword
CROSS JOIN digital_qa_ppt_keyword_config material
WHERE keyword.kind = 'department'
  AND material.kind = 'material-type'
  AND NOT EXISTS (
      SELECT 1
      FROM digital_qa_ppt_department_keyword_handler existing
      WHERE existing.config_id = keyword.id
        AND existing.material_type_id IS NOT NULL
  );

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

-- 按材料类型和部门维护配置，迁移前的共享通知名单暂时保留空类型。
CREATE TABLE digital_qa_ppt_department_settings (
    material_type_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id),
    department TEXT NOT NULL,
    supervisor_ids TEXT NOT NULL DEFAULT '[]',
    custom_rules BOOLEAN NOT NULL DEFAULT FALSE,
    ignore_rules TEXT NOT NULL DEFAULT '[]',
    keyword_handlers BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (material_type_id, department)
);

COMMENT ON TABLE digital_qa_ppt_department_settings IS '按材料类型和部门保存例会材料的督办、忽略规则和关键词经办人设置';
COMMENT ON COLUMN digital_qa_ppt_department_settings.material_type_id IS '材料类型配置主键';
COMMENT ON COLUMN digital_qa_ppt_department_settings.department IS '设置所属部门的名称';
COMMENT ON COLUMN digital_qa_ppt_department_settings.supervisor_ids IS '督办人的统一认证号，保存为 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_department_settings.custom_rules IS '该部门是否使用独立的忽略规则';
COMMENT ON COLUMN digital_qa_ppt_department_settings.ignore_rules IS '部门独立忽略规则，保存为 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_department_settings.keyword_handlers IS '该部门是否启用关键词指定经办人';

ALTER TABLE digital_qa_ppt_report_notification
    ADD COLUMN material_type_id BIGINT REFERENCES digital_qa_ppt_keyword_config(id);

ALTER TABLE digital_qa_ppt_report_notification
    DROP CONSTRAINT digital_qa_ppt_report_notification_pkey;

ALTER TABLE digital_qa_ppt_report_notification
    ADD CONSTRAINT uq_ppt_report_notification_type_department UNIQUE (material_type_id, department);

COMMENT ON COLUMN digital_qa_ppt_report_notification.department IS '配置所属部门名称，与材料类型共同确定通知名单';

-- 将共享通知名单按现有材料类型初始化，保留此前维护的独立名单。
INSERT INTO digital_qa_ppt_report_notification (material_type_id, department, recipients_to, recipients_cc)
SELECT t.id, n.department, n.recipients_to, n.recipients_cc
FROM digital_qa_ppt_report_notification n
CROSS JOIN digital_qa_ppt_keyword_config t
WHERE n.material_type_id IS NULL AND t.kind = 'material-type'
  AND NOT EXISTS (
      SELECT 1 FROM digital_qa_ppt_report_notification current_config
      WHERE current_config.material_type_id = t.id AND current_config.department = n.department
  );

-- 部门配置同时包含督办人、独立忽略规则和关键词经办人开关。
WITH supervisor_accounts AS (
    SELECT department_assignments::json AS assignments,
           json_object_keys(department_assignments::json) AS user_id
    FROM digital_qa_ppt_feedback_supervisors
    WHERE config_id = 1
),
expanded_supervisor_departments AS (
    SELECT user_id,
           json_array_elements_text(json_extract_path(assignments, user_id)) AS department
    FROM supervisor_accounts
),
supervisor_departments AS (
    SELECT DISTINCT user_id, department
    FROM expanded_supervisor_departments
    WHERE length(trim(department)) > 0
),
supervisors AS (
    SELECT department, json_agg(user_id ORDER BY user_id)::text AS supervisor_ids
    FROM supervisor_departments
    GROUP BY department
),
department_rules AS (
    SELECT department, rule_type AS "ruleType", rule_value AS "ruleValue", rule_scope AS "ruleScope", enabled
    FROM digital_qa_ppt_material_ignore_rule
    WHERE department IS NOT NULL
),
rules AS (
    SELECT department, json_agg(row_to_json(r) ORDER BY "ruleType", "ruleValue", "ruleScope")::text AS ignore_rules
    FROM department_rules r
    WHERE "ruleType" <> 'OVERRIDE'
    GROUP BY department
),
keyword_departments AS (
    SELECT name AS department
    FROM digital_qa_ppt_keyword_config
    WHERE kind = 'department-keyword-handlers'
),
departments AS (
    SELECT department FROM supervisors
    UNION SELECT department FROM department_rules
    UNION SELECT department FROM keyword_departments
)
INSERT INTO digital_qa_ppt_department_settings
    (material_type_id, department, supervisor_ids, custom_rules, ignore_rules, keyword_handlers)
SELECT t.id, d.department, COALESCE(s.supervisor_ids, '[]'),
       EXISTS (SELECT 1 FROM department_rules r WHERE r.department = d.department),
       COALESCE(r.ignore_rules, '[]'), k.department IS NOT NULL
FROM departments d
CROSS JOIN digital_qa_ppt_keyword_config t
LEFT JOIN supervisors s ON s.department = d.department
LEFT JOIN rules r ON r.department = d.department
LEFT JOIN keyword_departments k ON k.department = d.department
WHERE t.kind = 'material-type'
  AND NOT EXISTS (
      SELECT 1 FROM digital_qa_ppt_department_settings current_config
      WHERE current_config.material_type_id = t.id AND current_config.department = d.department
  );

-- 没有材料类型的安装保留原始记录，供后续补录归属。
DELETE FROM digital_qa_ppt_report_notification
WHERE material_type_id IS NULL
  AND EXISTS (SELECT 1 FROM digital_qa_ppt_keyword_config WHERE kind = 'material-type');

COMMENT ON TABLE digital_qa_ppt_report_notification IS '按材料类型和部门保存报告默认通知名单';
COMMENT ON COLUMN digital_qa_ppt_report_notification.material_type_id IS '材料类型配置 ID，空值仅用于保留尚未迁移的旧数据';

ALTER TABLE digital_qa_ppt_finding_feedback ADD COLUMN IF NOT EXISTS handler_feedback TEXT;
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.handler_feedback IS '该次反馈修订的经办人分栏说明及截图引用，按经办人认证号索引；空键用于未分派事项，NULL 表示历史共享反馈';
