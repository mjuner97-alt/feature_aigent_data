WITH metric AS (
    SELECT
        m.code,
        m.name AS metric_name,
        TO_CHAR(CURRENT_DATE, 'YYYY-MM-DD') AS batch_date
    FROM skill_dependency_metric m
),
manager_cfg AS (
    SELECT
        c.id,
        c.task_name,
        CASE
            WHEN CAST(c.exec_config AS text) LIKE '%SkillJobTriggerService%'
             AND CAST(c.exec_config AS text) LIKE '%exportRiskModelData%'
            THEN CAST(CAST(c.exec_config AS text) AS json)
        END AS config_json
    FROM productsgaussdb.ds_batch_task_cfg c
    WHERE c.task_type = 'MANAGER'
      AND c.enabled_flag = '1'
),
dependency AS (
    SELECT DISTINCT
        m.code,
        m.metric_name,
        m.batch_date,
        c.id AS trigger_task_id,
        c.task_name AS trigger_task_name,
        d.depend_task_id AS upstream_task_id
    FROM metric m
    LEFT JOIN manager_cfg c
        ON (c.config_json -> 'parameters' -> 1 ->> 'value') = m.code
       AND (c.config_json ->> 'className') =
           'com.icbc.tmsp.service.aiAgentService.SkillJobTriggerService'
       AND (c.config_json ->> 'methodName') = 'exportRiskModelData'
    LEFT JOIN productsgaussdb.ds_batch_job_dep d
        ON d.task_id = c.id
       AND d.enabled_flag = '1'
)
SELECT
    d.code AS "指标编码",
    d.metric_name AS "指标名称",
    d.batch_date AS "批次日期",
    d.trigger_task_id AS "通知任务ID",
    d.trigger_task_name AS "通知任务名称",
    d.upstream_task_id AS "上游依赖任务ID",
    u.task_name AS "上游依赖任务名称",
    e.task_status AS "上游执行状态",
    e.start_time AS "上游实际开始时间",
    e.end_time AS "上游结束时间",
    CASE
        WHEN d.trigger_task_id IS NULL THEN '未匹配到通知任务'
        WHEN d.upstream_task_id IS NULL THEN '未配置启用的上游依赖'
        WHEN e.id IS NULL THEN '未查到该批次执行记录'
        WHEN e.task_status = 'SUCCESS' THEN '本次执行成功'
        ELSE '本次执行未成功'
    END AS "执行判定"
FROM dependency d
LEFT JOIN productsgaussdb.ds_batch_task_cfg u
    ON u.id = d.upstream_task_id
LEFT JOIN productsgaussdb.ds_batch_task_exec e
    ON e.task_id = d.upstream_task_id
   AND e.batch_date = d.batch_date
   AND e.enabled_flag = '1'
ORDER BY
    d.code,
    d.trigger_task_id,
    d.upstream_task_id,
    e.create_time,
    e.id;
