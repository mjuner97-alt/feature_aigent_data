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

COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.material_type_id IS '适用材料类型配置主键，经办人关联行为空。部门关键词按显式关联的材料类型参与识别';
