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
