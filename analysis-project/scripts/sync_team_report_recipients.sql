-- 在业务库的同一会话中执行整份脚本。默认回滚，并输出拟修改的名单。
-- 核对结果后，将末尾的 ROLLBACK 改为 COMMIT 并重新执行。
-- 同步按部门名和团队名匹配。广场已有团队但名单为空时，同步为空数组。
-- 广场没有对应团队时，保留报告已有名单。
BEGIN;
SET TRANSACTION ISOLATION LEVEL READ COMMITTED;

CREATE TEMP TABLE team_recipient_sync_flows (
    flow_id BIGINT PRIMARY KEY,
    task_name TEXT NOT NULL
) ON COMMIT DELETE ROWS;
COMMENT ON TABLE team_recipient_sync_flows IS '本次同步锁定的团队报告任务范围';
COMMENT ON COLUMN team_recipient_sync_flows.flow_id IS '已锁定的 skill_flow 主键';
COMMENT ON COLUMN team_recipient_sync_flows.task_name IS '同步结果中展示的长任务名称';

-- 与应用保存配置和创建批次使用同一把任务行锁，按任务 ID 顺序加锁。
-- 将 CAST(NULL AS text) 中的 NULL 改成单引号包住的完整任务名即可精确筛选。
-- NULL 表示全部团队报告。存在同名任务时会匹配全部同名团队报告。
INSERT INTO team_recipient_sync_flows (flow_id, task_name)
SELECT f.id, f.name
FROM skill_flow f
 CROSS JOIN (SELECT CAST(NULL AS text) AS task_name) settings
WHERE CASE WHEN length(trim(f.team_report_json)) > 0
           THEN f.team_report_json::json ->> 'reportType' END = 'TEAM'
  AND (settings.task_name IS NULL OR f.name = settings.task_name)
ORDER BY f.id
FOR UPDATE OF f;

SELECT flow_id AS matched_flow_id, task_name
FROM team_recipient_sync_flows
ORDER BY flow_id;

-- 旧版 JSON 对象由应用迁入参数池。若这里有结果，先通过应用保存相应流程，再重跑。
SELECT f.id AS legacy_flow_id
FROM team_recipient_sync_flows scope
JOIN skill_flow f ON f.id = scope.flow_id
WHERE CASE WHEN json_typeof(NULLIF(trim(f.team_report_json), '')::json -> 'targets') = 'array'
           THEN json_array_length(NULLIF(trim(f.team_report_json), '')::json -> 'targets') ELSE 0 END > 0
ORDER BY f.id;

WITH configured_teams AS (
    SELECT DISTINCT dev_dept, stat_group
    FROM long_task_report_notify_person
    WHERE (record_kind = 'TEAM' OR (record_kind = 'PERSON' AND enabled = TRUE))
      AND length(trim(dev_dept)) > 0
      AND length(trim(stat_group)) > 0
), ranked_people AS (
    SELECT dev_dept, stat_group, trim(user_id) AS user_id, recipient_type, sort_order, id,
           row_number() OVER (
               PARTITION BY dev_dept, stat_group, trim(user_id)
               ORDER BY CASE WHEN recipient_type = 'TO' THEN 0 ELSE 1 END, sort_order, id
           ) AS recipient_rank
    FROM long_task_report_notify_person
    WHERE record_kind = 'PERSON'
      AND enabled = TRUE
      AND length(trim(user_id)) > 0
), recipient_lists AS (
    SELECT dev_dept, stat_group, recipient_type,
           array_to_json(array_agg(user_id ORDER BY sort_order, id))::text AS user_ids_json
    FROM ranked_people
    WHERE recipient_rank = 1
    GROUP BY dev_dept, stat_group, recipient_type
), changes AS (
    SELECT p.id, scope.task_name, source.dev_dept, source.stat_group,
           p.to_receivers_json AS previous_to, p.cc_receivers_json AS previous_cc,
           coalesce(t.user_ids_json, '[]') AS new_to,
           coalesce(c.user_ids_json, '[]') AS new_cc
    FROM team_recipient_sync_flows scope
    JOIN long_task_report_param p ON p.flow_id = scope.flow_id
    JOIN configured_teams source
      ON source.dev_dept = (p.params_json::json ->> 'dev_dept')
     AND source.stat_group = (p.params_json::json ->> 'stat_group')
    LEFT JOIN recipient_lists t
      ON t.dev_dept = source.dev_dept AND t.stat_group = source.stat_group AND t.recipient_type = 'TO'
    LEFT JOIN recipient_lists c
      ON c.dev_dept = source.dev_dept AND c.stat_group = source.stat_group AND c.recipient_type = 'CC'
    WHERE (p.params_json::json ->> 'report_type') = '团队报告'
      AND length(trim(p.team_id)) > 0
)
UPDATE long_task_report_param p
SET to_receivers_json = changes.new_to,
    cc_receivers_json = changes.new_cc,
    updated_at = CURRENT_TIMESTAMP
FROM changes
WHERE p.id = changes.id
  AND (p.to_receivers_json IS DISTINCT FROM changes.new_to
       OR p.cc_receivers_json IS DISTINCT FROM changes.new_cc)
RETURNING p.flow_id, changes.task_name, p.id AS report_param_id, changes.dev_dept, changes.stat_group,
          changes.previous_to, p.to_receivers_json AS new_to,
          changes.previous_cc, p.cc_receivers_json AS new_cc;

DROP TABLE team_recipient_sync_flows;
ROLLBACK;
