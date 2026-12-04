-- 在 gauss-common 公共库的应用 schema 中执行。
-- 指标关联、依赖关系和执行状态取自指标配置及 productsgaussdb 下的三张调度源表。
CREATE TABLE IF NOT EXISTS skill_metric_task_monitor (
    batch_date         VARCHAR(100) NOT NULL,
    metric_code        VARCHAR(64)  NOT NULL,
    trigger_task_id    VARCHAR(100) NOT NULL,
    upstream_task_id   VARCHAR(200) NOT NULL,
    upstream_task_name VARCHAR(400),
    execution_id       VARCHAR(100),
    task_status        VARCHAR(400),
    plan_start_time    TIMESTAMP(0),
    start_time         TIMESTAMP(0),
    end_time           TIMESTAMP(0),
    checked_at         TIMESTAMP(0) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_skill_metric_task_monitor
        PRIMARY KEY (batch_date, metric_code, trigger_task_id, upstream_task_id)
);

COMMENT ON TABLE skill_metric_task_monitor IS '指标上游任务批次监控快照，每个批次、指标、通知任务和上游任务组合一条';
COMMENT ON COLUMN skill_metric_task_monitor.batch_date IS '第三方批次日期，保留 ds_batch_task_exec.batch_date 的字符串格式';
COMMENT ON COLUMN skill_metric_task_monitor.metric_code IS '指标业务编码，关联 skill_dependency_metric.code 和通知任务调用参数';
COMMENT ON COLUMN skill_metric_task_monitor.trigger_task_id IS '第三方通知任务配置 ID，关联 ds_batch_task_cfg.id';
COMMENT ON COLUMN skill_metric_task_monitor.upstream_task_id IS '第三方上游依赖任务 ID，对应 ds_batch_job_dep.depend_task_id';
COMMENT ON COLUMN skill_metric_task_monitor.upstream_task_name IS '第三方上游任务名称';
COMMENT ON COLUMN skill_metric_task_monitor.execution_id IS '本次判定采用的上游执行实例 ID，未查到有效执行记录时为空';
COMMENT ON COLUMN skill_metric_task_monitor.task_status IS '上游执行实例原始状态，SUCCESS 表示该依赖就绪，未查到有效执行记录时为空';
COMMENT ON COLUMN skill_metric_task_monitor.plan_start_time IS '上游执行实例计划开始时间';
COMMENT ON COLUMN skill_metric_task_monitor.start_time IS '上游执行实例实际开始时间';
COMMENT ON COLUMN skill_metric_task_monitor.end_time IS '上游执行实例结束时间';
COMMENT ON COLUMN skill_metric_task_monitor.checked_at IS '最近一次查询源表并更新快照的时间，更新快照时同步写入';
