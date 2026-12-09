-- 合并例会材料配置、反馈地址、云文档反馈开关及版本板块经办人的高斯迁移。

-- V20261208.1__ppt_material_configuration.sql
-- 例会材料“章节归属”板块模式：材料类型行记录板块归属模式，板块行记录章节映射序号。
-- section_mode：NULL / 'TITLE' = 标题预设；'CHAPTER' = 章节归属；'NONE' = 无板块。
ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN section_mode VARCHAR(16);

-- sort_no：章节归属模式下板块（kind='board'）的章节映射序号，类型内必填且唯一，由应用层校验。
ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN sort_no INTEGER;

-- 数据库层兜底：同一材料类型内章节序号不允许重复，存量 NULL 行互不冲突。
CREATE UNIQUE INDEX uk_ppt_board_sort_no
    ON digital_qa_ppt_keyword_config (material_type_id, sort_no)
    WHERE kind = 'board' AND sort_no IS NOT NULL;

COMMENT ON COLUMN digital_qa_ppt_keyword_config.section_mode IS '材料类型的默认板块归属模式：NULL 或 TITLE 为标题预设，CHAPTER 为按章节序号归属，NONE 为无板块';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.sort_no IS '章节归属模式下板块对应的章节序号（正整数），同材料类型内唯一';

-- 保留旧版部门配置的通知地址列，并清理其他表曾使用的同名列。
ALTER TABLE digital_qa_ppt_department_settings ADD COLUMN detail_url VARCHAR(2048);
COMMENT ON COLUMN digital_qa_ppt_department_settings.detail_url IS '旧版部门配置使用的通知地址，现行通知按材料类型和版本取值';

ALTER TABLE digital_qa_ppt_keyword_config DROP COLUMN IF EXISTS detail_url;
ALTER TABLE digital_qa_ppt_material_version DROP COLUMN IF EXISTS detail_url;
ALTER TABLE digital_qa_ppt_material_batch DROP COLUMN IF EXISTS detail_url;

-- 材料类型控制通知字段的显示，上传时填写的信息随材料版本保存。
ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN notification_fields INTEGER NOT NULL DEFAULT 0;
COMMENT ON COLUMN digital_qa_ppt_keyword_config.notification_fields IS '材料类型的通知选项位掩码：1=云文档反馈地址，2=网讯地址，4=明细地址，8=材料联系人，16=材料分解完成后通知组织督办人';

ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_material_type_id BIGINT;
ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_news_url VARCHAR(1024);
ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_detail_url VARCHAR(1024);
ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_contact_image TEXT;

COMMENT ON COLUMN digital_qa_ppt_material_version.notification_material_type_id IS '上传该版本时的材料类型配置ID，用于读取通知字段开关';
COMMENT ON COLUMN digital_qa_ppt_material_version.notification_news_url IS '上传该版本时填写的网讯地址';
COMMENT ON COLUMN digital_qa_ppt_material_version.notification_detail_url IS '上传该版本时填写的材料明细地址';
COMMENT ON COLUMN digital_qa_ppt_material_version.notification_contact_image IS '上传该版本时提供的材料联系人图片，以Base64数据URI存储，用于内嵌到通知正文';

-- 经办人分派规则以材料类型和责任部门为作用域。
CREATE TABLE digital_qa_ppt_department_routing (
    material_type_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id) ON DELETE CASCADE,
    department VARCHAR(512) NOT NULL,
    section_mode VARCHAR(16) NOT NULL CHECK (section_mode IN ('TITLE', 'CHAPTER', 'NONE')),
    handler_source VARCHAR(16) NOT NULL CHECK (handler_source IN ('TITLE', 'BOARD', 'PRESET')),
    preset_handlers TEXT NOT NULL,
    board_handlers TEXT NOT NULL,
    PRIMARY KEY (material_type_id, department)
);

COMMENT ON TABLE digital_qa_ppt_department_routing IS '材料分析部门归属与经办人兜底规则，按材料类型和责任部门维护';
COMMENT ON COLUMN digital_qa_ppt_department_routing.material_type_id IS '材料类型配置主键，关联 digital_qa_ppt_keyword_config.id';
COMMENT ON COLUMN digital_qa_ppt_department_routing.department IS '命中事项的责任部门名称';
COMMENT ON COLUMN digital_qa_ppt_department_routing.section_mode IS '该部门的板块归属方式：TITLE 为标题预设，CHAPTER 为按章节序号归属，NONE 为无板块';
COMMENT ON COLUMN digital_qa_ppt_department_routing.handler_source IS '未取得关键字经办人时的兜底来源：TITLE 为标题经办人，BOARD 为板块经办人，PRESET 为部门预设经办人';
COMMENT ON COLUMN digital_qa_ppt_department_routing.preset_handlers IS '部门预设经办人的统一认证号 JSON 数组，用于 PRESET 兜底';
COMMENT ON COLUMN digital_qa_ppt_department_routing.board_handlers IS '板块主键到经办人统一认证号数组的 JSON 映射，用于 BOARD 兜底';

ALTER TABLE digital_qa_ppt_slide ADD COLUMN chapter_number INTEGER;
ALTER TABLE digital_qa_ppt_slide ADD COLUMN department_routed BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN digital_qa_ppt_slide.chapter_number IS '从本页标题解析出的章节序号，用于匹配按章节归属的板块；未解析出章节时为空';
COMMENT ON COLUMN digital_qa_ppt_slide.department_routed IS '本页是否已按部门规则自动完成归属判定，为真时可跳过页面级板块分派';

-- V20261208.2__ppt_department_feedback_address.sql
ALTER TABLE digital_qa_ppt_department_settings ADD COLUMN feedback_url VARCHAR(1024);
COMMENT ON COLUMN digital_qa_ppt_department_settings.feedback_url IS '按材料类型和部门设置的通知反馈地址';

-- V20261208.3__ppt_version_cloud_doc_feedback.sql
ALTER TABLE digital_qa_ppt_material_version ADD COLUMN notification_cloud_doc_feedback BOOLEAN NOT NULL DEFAULT FALSE;
COMMENT ON COLUMN digital_qa_ppt_material_version.notification_cloud_doc_feedback IS '上传该版本时是否勾选通过云文档反馈';
COMMENT ON COLUMN digital_qa_ppt_department_settings.feedback_url IS '按材料类型和部门设置的云文档反馈地址';

-- V20261209.1__ppt_version_board_handlers.sql
ALTER TABLE digital_qa_ppt_material_version ADD COLUMN import_board_handlers JSONB NOT NULL DEFAULT '{}';
COMMENT ON COLUMN digital_qa_ppt_material_version.import_board_handlers IS '上传核对补充的经办人，按该版本的板块和责任部门记录';
