-- 在业务库的同一会话中执行整份脚本，默认回滚并输出拟修改的执行名单。
-- 核对结果后，将末尾的 ROLLBACK 改为 COMMIT 并重新执行。
-- 本脚本更新已提交批次的有序 TO/CC 快照。未来批次的配置使用 sync_team_report_recipients.sql 同步。
-- 匹配依据为执行提交时记录的部门和团队。广场无对应团队则保留原名单，已配置的空名单转成 NULL。
BEGIN;
SET TRANSACTION ISOLATION LEVEL READ COMMITTED;

WITH settings AS (
    -- NULL 表示全部团队报告。也可填单引号包住的完整任务名，同名任务会一起匹配。
    -- ACTIVE 对应在途执行。改为 COMPLETED_UNSENT 后，仅同步已生成报告且没有成功或在途投递的执行。
    SELECT CAST(NULL AS text) AS task_name, 'ACTIVE' AS execution_scope
), configured_teams AS (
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
           string_agg(user_id, ',' ORDER BY sort_order, id) AS user_ids_csv
    FROM ranked_people
    WHERE recipient_rank = 1
    GROUP BY dev_dept, stat_group, recipient_type
), changes AS (
    SELECT e.id, e.status AS execution_status, f.name AS task_name, source.dev_dept, source.stat_group,
           e.notify_receivers_snapshot AS previous_to, e.cc_receivers_snapshot AS previous_cc,
           t.user_ids_csv AS new_to, c.user_ids_csv AS new_cc
    FROM skill_flow_execution e
    JOIN skill_flow f ON f.id = e.flow_id
    CROSS JOIN settings
    JOIN configured_teams source
      ON source.dev_dept = (NULLIF(trim(e.public_params_json), '')::json ->> 'dev_dept')
     AND source.stat_group = (NULLIF(trim(e.public_params_json), '')::json ->> 'stat_group')
    LEFT JOIN recipient_lists t
      ON t.dev_dept = source.dev_dept AND t.stat_group = source.stat_group AND t.recipient_type = 'TO'
    LEFT JOIN recipient_lists c
      ON c.dev_dept = source.dev_dept AND c.stat_group = source.stat_group AND c.recipient_type = 'CC'
    WHERE e.batch_id IS NOT NULL
      AND (
          (settings.execution_scope = 'ACTIVE'
           AND e.status IN ('WAITING_METRICS', 'QUEUED', 'RUNNING', 'SUMMARIZING'))
          OR
          (settings.execution_scope = 'COMPLETED_UNSENT'
           AND e.status IN ('SUCCESS', 'PARTIAL_SUCCESS')
           AND length(trim(e.report_path)) > 0
           AND NOT EXISTS (
               SELECT 1
               FROM skill_flow_notification n
               WHERE n.flow_execution_id = e.id AND n.status IN ('PENDING', 'SENDING', 'ACCEPTED', 'SENT')
           )
           AND NOT EXISTS (
               SELECT 1
               FROM skill_flow_notification_history h
               WHERE h.flow_execution_id = e.id AND h.status IN ('PENDING', 'SENDING', 'ACCEPTED', 'SENT')
           ))
      )
      AND (NULLIF(trim(e.public_params_json), '')::json ->> 'report_type') = '团队报告'
      AND (settings.task_name IS NULL OR f.name = settings.task_name)
      AND (e.notify_receivers_snapshot IS DISTINCT FROM t.user_ids_csv
           OR e.cc_receivers_snapshot IS DISTINCT FROM c.user_ids_csv)
    ORDER BY e.id
    FOR UPDATE OF e
)
UPDATE skill_flow_execution e
SET notify_receivers_snapshot = changes.new_to,
    cc_receivers_snapshot = changes.new_cc
FROM changes
WHERE e.id = changes.id
  AND e.status = changes.execution_status
RETURNING e.id AS execution_id, e.flow_id, changes.task_name, e.batch_id, e.status,
          changes.dev_dept, changes.stat_group, changes.previous_to, e.notify_receivers_snapshot AS new_to,
          changes.previous_cc, e.cc_receivers_snapshot AS new_cc;

ROLLBACK;
