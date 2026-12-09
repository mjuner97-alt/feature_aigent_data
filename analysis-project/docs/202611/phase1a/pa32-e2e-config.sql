-- =====================================================================
-- PA-32 复合双分支 E2E 测试配置包（一次性执行，目标库 = gauss 客户库 schema remote_app）
-- 测试问题: 11月版本国库组的缺陷密度和那个人的缺陷密度最高
-- 预期路由: COMPOUND_BRANCH_SHAPE_MISMATCH → UNCERTAIN → 整体转 Probe/Agent (PA-32)
-- 配套文件:
--   workspace/scripts/555153205/pa32_defect_density_demo.py   (demo 脚本)
--   workspace/skills/pa32_defect_density_demo/SKILL.md        (demo skill)
-- ⚠️ 本文件含真实台账写入 (§6) 与全局路由配置 (§4/§5)，执行前先跑 §0 前置核查，
--    执行后跑 §8 验证查询；回滚见 §9。
-- =====================================================================

-- ---------------------------------------------------------------------
-- §0 前置核查（手工执行，确认无冲突再继续）
-- ---------------------------------------------------------------------
-- 0.1 台账快照月份与「国库组」是否已存在（真值域是否已含该组）
SELECT MAX("统计月份") AS 快照月份 FROM developer_pl_person_info_t;
SELECT DISTINCT "统计组" FROM developer_pl_person_info_t WHERE "统计组" LIKE '%国库%';
-- 0.2 注册 ID 是否已被占用
SELECT sql_id FROM sql_registry WHERE sql_id = 'pa32_defect_density';
SELECT script_id FROM script_registry WHERE script_id = 'pa32_defect_density_demo';
SELECT skill_name FROM skill_routing_metadata WHERE skill_name = 'pa32_defect_density_demo';
-- 0.3 台账列名核对（INSERT 列清单必须与实际一致，缺列则修 §6）
SELECT column_name FROM information_schema.columns
 WHERE table_name = 'developer_pl_person_info_t' ORDER BY ordinal_position;

-- ---------------------------------------------------------------------
-- §1 demo 数据表 DDL + 种子数据（2026年11月份版本 为主口径）
--     预期答案锚点:
--       组级  国库组 = 35/85 ≈ 0.41   清算组 = 26/55 ≈ 0.47
--       人轴  全局 top-1 = 赵六(清算组, 0.80)  ≠  国库组内 top = 王五(0.50)
--       —— 两个 top 不同源，证明 Probe 组分支与 Agent 人轴分支口径独立
-- ---------------------------------------------------------------------
CREATE TABLE pa32_defect_density_demo_t (
    "版本"        VARCHAR(64)  NOT NULL,
    "统计组"      VARCHAR(64)  NOT NULL,
    "姓名"        VARCHAR(64)  NOT NULL,
    "统一认证号"  VARCHAR(32)  NOT NULL,
    "缺陷数"      INT          NOT NULL,
    "代码千行数"  NUMERIC(10,2) NOT NULL
);

INSERT INTO pa32_defect_density_demo_t ("版本","统计组","姓名","统一认证号","缺陷数","代码千行数") VALUES
    ('2026年11月份版本','国库组','王五','PAPA32001',15,30.00),
    ('2026年11月份版本','国库组','张三','PAPA32002',12,30.00),
    ('2026年11月份版本','国库组','李四','PAPA32003', 8,25.00),
    ('2026年11月份版本','清算组','赵六','PAPA32004',20,25.00),
    ('2026年11月份版本','清算组','钱七','PAPA32005', 6,30.00),
    ('2026年12月份版本','国库组','王五','PAPA32001', 5,30.00);  -- 12月对照行: 验证版本过滤

-- ---------------------------------------------------------------------
-- §2 SQL 注册（sql_registry；脚本内 _sql_registry 按 sql_id 取用）
--     仅 version 一参：组/人过滤在 pandas 侧，一条 SQL 服务组分支与人分支
-- ---------------------------------------------------------------------
INSERT INTO sql_registry (sql_id, name, description, datasource, sql_template, params_schema, enabled, created_by, created_at, updated_at)
VALUES ('pa32_defect_density',
        'PA-32 缺陷密度 demo 取数',
        '按版本取缺陷密度明细(版本/统计组/姓名/认证号/缺陷数/千行数), 组与人过滤在脚本侧',
        'gauss',
        'SELECT "版本","统计组","姓名","统一认证号","缺陷数","代码千行数" FROM pa32_defect_density_demo_t WHERE "版本" IN (:version)',
        '[{"name":"version","type":"array","required":true,"description":"版本计划, 如 2026年11月份版本"}]',
        1, 'pa32-e2e', now(), now());

-- ---------------------------------------------------------------------
-- §3 脚本注册（script_registry；.py 须已部署 workspace/scripts/555153205/）
-- ---------------------------------------------------------------------
INSERT INTO script_registry (script_id, name, description, script_path, datasources, params_schema, timeout_seconds, enabled, created_by, created_at, updated_at)
VALUES ('pa32_defect_density_demo',
        'PA-32 缺陷密度 demo（组级聚合+人轴排行）',
        'PA-32 复合双分支 E2E demo: 组级 SUM/SUM 聚合 + 个人密度排行(topN 截断), 配套 skill=pa32_defect_density_demo',
        '555153205/pa32_defect_density_demo.py',
        '["gauss"]',
        '[{"name":"version","type":"array","required":true,"description":"版本计划, 如 2026年11月份版本"},'
        '{"name":"groupName","type":"array","required":false,"description":"统计组(组级分支)"},'
        '{"name":"perName","type":"array","required":false,"description":"姓名过滤"},'
        '{"name":"perNo","type":"array","required":false,"description":"统一认证号过滤"},'
        '{"name":"topN","type":"number","required":false,"description":"个人排行截断条数(人轴 argmax 传 1)"}]',
        120, 1, 'pa32-e2e', now(), now());

-- ---------------------------------------------------------------------
-- §4 skill 路由元数据（⚠️ 先启动应用让 BuiltinSkillRegistrar 从 SKILL.md
--     自动建行，再执行本节 UPDATE；自动行只有 name 派生词，无层级词/无 script 绑定）
--     ⚠️ level2_keywords 必须含「缺陷密度」：SkillCandidateSelector 排序键为
--     explicit → domainHit → depth(命中深度, 来自 skill 自身层级词) → globalRank
--     (行模型 skill_keyword_line, L1 不进索引) → name。context_demo_code_quality
--     的 L1「缺陷」与 pa32 的 L1「缺陷密度」同位置命中, 深度同为 1, L1-only 平局
--     落 name → context_demo 胜出, 而 top-1 落在无 script_id 的保底 skill 时
--     planSingle 落空 → 整轮让位 supervisor, seam 永远拿不到 plan。
--     把「缺陷密度」同时配到 pa32 自身 level2 → 命中深度 2 > 1, pa32 必为 top-1。
--     (skill_routing_metadata.priority 不是 selector 排序键, 改它无效。)
-- ---------------------------------------------------------------------
UPDATE skill_routing_metadata
   SET short_summary = 'PA-32 缺陷密度 demo: 组级聚合与人轴 topN 排行双形态, 用于复合双分支路由 E2E',
       keywords      = '["缺陷密度"]',
       level1_keywords = '["缺陷密度"]',
       level2_keywords = '["缺陷密度"]',
       script_id     = 'pa32_defect_density_demo',
       param_mapping = '{"version":"versionPlan","groupName":"groupName","perName":"perName","perNo":"perNo"}',
       active        = TRUE,
       updated_at    = now()
 WHERE skill_name = 'pa32_defect_density_demo';

-- ---------------------------------------------------------------------
-- §5 标签配置（⚠️ 已废弃 2026/11/26：ToolRoutingToolType 枚举只有 SQL/API/SCRIPT，
--     没有 SKILL 常量；插入 tool_type='SKILL' 行会导致 SkillRoutingStartupAudit
--     启动失败 "No enum constant ToolRoutingToolType.SKILL"。
--     skill 可见性/路由完全由 skill_index + skill_routing_metadata 覆盖，本节不需要。）
-- ---------------------------------------------------------------------

-- ---------------------------------------------------------------------
-- §6 维度配置（人员台账：让「国库组」进入 统计组 真值域 + Q8 反填部门）
--     ⚠️ 统计月份绑定当前快照 max(统计月份)，否则快照过滤不可见
--     ⚠️ 部门取真实部门值（与既有真值域一致）；应用/产品线留 NULL 不污染真值域
--     ⚠️ 影响面：真值域新增「国库组」对全环境生效（若 §0.1 已存在则跳过本节）
-- ---------------------------------------------------------------------
INSERT INTO developer_pl_person_info_t ("统计月份","部门","统计组","应用","产品线","姓名","统一认证号","岗位角色")
SELECT MAX("统计月份"), '杭州开发一部', '国库组', NULL, NULL, 'PA32演示甲', 'PAPA32T99', '开发'
  FROM developer_pl_person_info_t;

-- ---------------------------------------------------------------------
-- §7 S-9 加工词表种子（⚠️ 占位节：生产实现未落地，仅 ShapeExtractorTest 桩）
--     拍板 C1（2026-11-26）：S-8/S-9 两表合一，新建独立 table，词表分立只收加工词。
--     实现落地后按实际表名/DDL 回填本节，种子词与测试桩一致：
--       最高(TOP_N) / 排名(RANKING) / 对比(COMPARISON) / 趋势(TREND)
--     未落地时的兜底行为：「最高」不进任何停用词（红线），残余门判
--     UNCONSUMED_RESIDUAL → 同样 UNCERTAIN → Probe/Agent，
--     仅原因码与 PA-32 断言不符（分支切分路径未走到）。
-- ---------------------------------------------------------------------
-- INSERT INTO <s9_lexicon_table 待定> (term, shape_type, enabled) VALUES
--     ('最高','TOP_N',TRUE), ('排名','RANKING',TRUE),
--     ('对比','COMPARISON',TRUE), ('趋势','TREND',TRUE);

-- ---------------------------------------------------------------------
-- §8 验证查询（配置执行后 + 重启后各跑一遍）
-- ---------------------------------------------------------------------
-- 8.1 数据正确性（对照 §1 预期锚点）
SELECT "统计组", SUM("缺陷数") AS 缺陷数, SUM("代码千行数") AS 千行数,
       ROUND(SUM("缺陷数")::numeric / NULLIF(SUM("代码千行数"),0), 4) AS 组密度
  FROM pa32_defect_density_demo_t
 WHERE "版本" = '2026年11月份版本' GROUP BY "统计组" ORDER BY 组密度 DESC;
SELECT "姓名","统计组","缺陷数","代码千行数",
       ROUND("缺陷数"::numeric / NULLIF("代码千行数",0), 4) AS 个人密度
  FROM pa32_defect_density_demo_t
 WHERE "版本" = '2026年11月份版本' ORDER BY 个人密度 DESC;
-- 8.2 注册齐全性
SELECT sql_id, enabled FROM sql_registry WHERE sql_id = 'pa32_defect_density';
SELECT script_id, enabled, script_path FROM script_registry WHERE script_id = 'pa32_defect_density_demo';
SELECT skill_name, level1_keywords, script_id, param_mapping, active
  FROM skill_routing_metadata WHERE skill_name = 'pa32_defect_density_demo';
SELECT tool_id, tool_type, enabled FROM tool_route_metadata WHERE tool_id = 'pa32_defect_density_demo';
-- 8.3 维度真值域（重启+缓存过期后「国库组」可被抽取为 groupName）
SELECT "统计月份","部门","统计组","姓名" FROM developer_pl_person_info_t
 WHERE "统计组" = '国库组'
   AND "统计月份" = (SELECT MAX("统计月份") FROM developer_pl_person_info_t);

-- ---------------------------------------------------------------------
-- §9 回滚（测试结束后清理）
-- ---------------------------------------------------------------------
-- DELETE FROM developer_pl_person_info_t WHERE "统一认证号" = 'PAPA32T99';
-- UPDATE tool_route_metadata SET enabled = FALSE, updated_at = now() WHERE tool_id = 'pa32_defect_density_demo' AND tool_type = 'SKILL';
-- UPDATE skill_routing_metadata SET active = FALSE, script_id = NULL, param_mapping = NULL, level1_keywords = '[]', updated_at = now() WHERE skill_name = 'pa32_defect_density_demo';
-- UPDATE script_registry SET enabled = 0 WHERE script_id = 'pa32_defect_density_demo';
-- UPDATE sql_registry SET enabled = 0 WHERE sql_id = 'pa32_defect_density';
-- DROP TABLE pa32_defect_density_demo_t;
