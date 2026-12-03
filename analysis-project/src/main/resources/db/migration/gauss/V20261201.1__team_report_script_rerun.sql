ALTER TABLE skill_flow_execution ADD COLUMN IF NOT EXISTS script_rerun BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN skill_flow_execution.script_rerun IS '执行是否曾按脚本重跑；重新执行的脚本绕过缓存，报告由触发人手动发通知';
