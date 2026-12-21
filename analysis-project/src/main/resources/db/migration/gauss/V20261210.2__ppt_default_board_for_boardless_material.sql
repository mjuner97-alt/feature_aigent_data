-- 为无板块模式的历史材料补齐其唯一正式板块，已有归属和跳过的页面继续保留。
WITH default_boards AS (
    SELECT t.name AS material_type, MIN(b.name) AS board
    FROM digital_qa_ppt_keyword_config t
    JOIN digital_qa_ppt_keyword_config b ON b.material_type_id=t.id AND b.kind='board'
    WHERE t.kind='material-type' AND t.section_mode='NONE'
    GROUP BY t.id,t.name
    HAVING COUNT(*)=1
)
UPDATE digital_qa_ppt_slide s
SET assigned_section=d.board
FROM digital_qa_ppt_material_version v
JOIN digital_qa_ppt_material_batch b ON b.id=v.batch_id
JOIN default_boards d ON d.material_type=b.material_type
WHERE s.version_id=v.id AND s.assigned_section IS NULL AND NOT s.assignment_skipped
  AND COALESCE(s.recognition_type,'FULL') NOT IN ('SKIP','OUT_OF_SCOPE','NO_SCAN','RULE_CONFLICT');

-- 反馈和分派仍沿用原记录，只给当前有效且未归属的事项补齐其页面默认板块。
WITH default_boards AS (
    SELECT t.name AS material_type, MIN(b.name) AS board
    FROM digital_qa_ppt_keyword_config t
    JOIN digital_qa_ppt_keyword_config b ON b.material_type_id=t.id AND b.kind='board'
    WHERE t.kind='material-type' AND t.section_mode='NONE'
    GROUP BY t.id,t.name
    HAVING COUNT(*)=1
)
UPDATE digital_qa_ppt_finding f
SET chapter=d.board
FROM digital_qa_ppt_slide s
JOIN digital_qa_ppt_material_version v ON v.id=s.version_id
JOIN digital_qa_ppt_material_batch b ON b.id=v.batch_id
JOIN default_boards d ON d.material_type=b.material_type AND d.board=s.assigned_section
WHERE f.slide_id=s.id AND f.version_id=v.id AND f.chapter IS NULL
  AND f.status NOT IN ('DELETED','NOT_MATCHED');
