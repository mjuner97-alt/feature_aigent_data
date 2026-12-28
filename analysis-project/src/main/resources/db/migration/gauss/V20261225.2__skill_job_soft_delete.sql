-- 沿用独立任务表保存历史执行所需的名称、创建人和 Skill 关联，避免逐条复制历史。
ALTER TABLE skill_job ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMP;
COMMENT ON COLUMN skill_job.deleted_at IS '独立任务删除时间，非空时停止调度并隐藏配置，保留历史执行关联';
COMMENT ON COLUMN skill_job.name IS '独立任务名称，未删除任务间唯一，历史执行按任务 ID 关联原名称';
-- 先建有效任务唯一索引，再撤下全量唯一索引，确保更换过程中仍有唯一约束。
CREATE UNIQUE INDEX IF NOT EXISTS uk_skill_job_name_active ON skill_job(name) WHERE deleted_at IS NULL;
DROP INDEX IF EXISTS uk_skill_job_name;
