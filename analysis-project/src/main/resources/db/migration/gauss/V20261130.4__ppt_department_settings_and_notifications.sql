-- 合并例会材料异常识别、分派、反馈、规则及通知迁移。
-- 首次应用这些迁移时按顺序执行全文。已执行原迁移的库按版本核对，仅执行尚未应用的段落。
-- V20261123.4 重复的七段 SQL 已按其原始版本各保留一次。

-- ===== V20261117.1__ppt_anomaly_updates.sql =====
CREATE TABLE IF NOT EXISTS digital_qa_ppt_material_batch (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_material_version (
    id BIGSERIAL PRIMARY KEY,
    batch_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_batch(id),
    version_no INTEGER NOT NULL,
    version_name VARCHAR(128) NOT NULL,
    file_name VARCHAR(512) NOT NULL,
    file_path VARCHAR(2048) NOT NULL,
    file_sha256 VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'UPLOADED',
    uploaded_by VARCHAR(128) NOT NULL,
    uploaded_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (batch_id, version_no),
    UNIQUE (batch_id, file_sha256)
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_slide (
    id BIGSERIAL PRIMARY KEY,
    version_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_version(id),
    page_no INTEGER NOT NULL,
    title VARCHAR(512),
    extracted_json TEXT NOT NULL,
    image_path VARCHAR(2048),
    render_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    recognition_type VARCHAR(64),
    parse_status VARCHAR(32) NOT NULL DEFAULT 'PARSED',
    UNIQUE (version_id, page_no)
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_finding (
    id BIGSERIAL PRIMARY KEY,
    version_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_version(id),
    slide_id BIGINT NOT NULL REFERENCES digital_qa_ppt_slide(id),
    sequence_no INTEGER NOT NULL,
    chapter VARCHAR(512),
    title VARCHAR(512),
    region_name VARCHAR(256),
    table_no INTEGER,
    row_no INTEGER,
    source_text TEXT NOT NULL,
    anomaly_keyword VARCHAR(512),
    negation_keyword VARCHAR(512),
    auto_departments TEXT NOT NULL DEFAULT '[]',
    owner_user_id VARCHAR(128),
    status VARCHAR(64) NOT NULL DEFAULT 'PENDING_FEEDBACK',
    content_fingerprint VARCHAR(128) NOT NULL,
    version_relation VARCHAR(32) NOT NULL DEFAULT 'NEW',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (version_id, sequence_no)
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_finding_feedback (
    id BIGSERIAL PRIMARY KEY,
    finding_id BIGINT NOT NULL REFERENCES digital_qa_ppt_finding(id),
    judgement VARCHAR(32) NOT NULL,
    adjusted_departments TEXT NOT NULL DEFAULT '[]',
    explanation TEXT,
    user_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_detail_link (
    id BIGSERIAL PRIMARY KEY,
    batch_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_batch(id),
    alias_name VARCHAR(255) NOT NULL,
    target_url VARCHAR(2048) NOT NULL,
    ppt_title VARCHAR(512) NOT NULL,
    chapter VARCHAR(512),
    page_no INTEGER,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_mail_record (
    id BIGSERIAL PRIMARY KEY,
    version_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_version(id),
    department VARCHAR(255) NOT NULL,
    subject VARCHAR(512) NOT NULL,
    body TEXT NOT NULL,
    to_users TEXT NOT NULL DEFAULT '[]',
    cc_users TEXT NOT NULL DEFAULT '[]',
    status VARCHAR(32) NOT NULL DEFAULT 'PREVIEWED',
    sent_by VARCHAR(128) NOT NULL,
    sent_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS digital_qa_ppt_idx_version_batch ON digital_qa_ppt_material_version(batch_id, version_no);
CREATE INDEX IF NOT EXISTS digital_qa_ppt_idx_slide_version ON digital_qa_ppt_slide(version_id, page_no);
CREATE INDEX IF NOT EXISTS digital_qa_ppt_idx_finding_version_department ON digital_qa_ppt_finding(version_id, status);
CREATE INDEX IF NOT EXISTS digital_qa_ppt_idx_finding_owner ON digital_qa_ppt_finding(owner_user_id, status);

COMMENT ON TABLE digital_qa_ppt_material_batch IS 'PPT 异常分拣材料批次，承载同一组材料的多个稿件版本';
COMMENT ON COLUMN digital_qa_ppt_material_batch.id IS '材料批次主键';
COMMENT ON COLUMN digital_qa_ppt_material_batch.name IS '材料批次名称';
COMMENT ON COLUMN digital_qa_ppt_material_batch.created_by IS '批次创建人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_material_batch.created_at IS '批次创建时间';
COMMENT ON COLUMN digital_qa_ppt_material_batch.updated_at IS '批次最后更新时间';

COMMENT ON TABLE digital_qa_ppt_material_version IS 'PPT 异常分拣稿件版本，按材料批次内上传顺序递增';
COMMENT ON COLUMN digital_qa_ppt_material_version.id IS '稿件版本主键';
COMMENT ON COLUMN digital_qa_ppt_material_version.batch_id IS '所属材料批次 ID';
COMMENT ON COLUMN digital_qa_ppt_material_version.version_no IS '批次内版本序号，1 表示初稿';
COMMENT ON COLUMN digital_qa_ppt_material_version.version_name IS '版本显示名称，例如初稿、第二版或终稿';
COMMENT ON COLUMN digital_qa_ppt_material_version.file_name IS '上传时的原始 PPT 文件名';
COMMENT ON COLUMN digital_qa_ppt_material_version.file_path IS '服务器保存的 PPT 文件路径';
COMMENT ON COLUMN digital_qa_ppt_material_version.file_sha256 IS '上传文件 SHA-256 哈希，用于批次内重复文件校验';
COMMENT ON COLUMN digital_qa_ppt_material_version.status IS '版本状态，例如 UPLOADED、ANALYZED';
COMMENT ON COLUMN digital_qa_ppt_material_version.uploaded_by IS '版本上传人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_material_version.uploaded_at IS '版本上传时间';

COMMENT ON TABLE digital_qa_ppt_slide IS 'PPT 版本中的页面解析结果和页面渲染信息';
COMMENT ON COLUMN digital_qa_ppt_slide.id IS 'PPT 页面主键';
COMMENT ON COLUMN digital_qa_ppt_slide.version_id IS '所属稿件版本 ID';
COMMENT ON COLUMN digital_qa_ppt_slide.page_no IS 'PPT 页码，从 1 开始';
COMMENT ON COLUMN digital_qa_ppt_slide.title IS '页面标题或页面提取到的第一段标题文本';
COMMENT ON COLUMN digital_qa_ppt_slide.extracted_json IS '页面文字框和表格内容的 JSON 原文';
COMMENT ON COLUMN digital_qa_ppt_slide.image_path IS '整页 PPT 渲染图片路径';
COMMENT ON COLUMN digital_qa_ppt_slide.render_status IS '页面渲染状态，例如 PENDING、READY、UNAVAILABLE';
COMMENT ON COLUMN digital_qa_ppt_slide.recognition_type IS '页面识别类型';
COMMENT ON COLUMN digital_qa_ppt_slide.parse_status IS '页面解析状态';

COMMENT ON TABLE digital_qa_ppt_finding IS 'PPT 异常识别和部门分拣结果';
COMMENT ON COLUMN digital_qa_ppt_finding.id IS '异常结果主键';
COMMENT ON COLUMN digital_qa_ppt_finding.version_id IS '所属稿件版本 ID';
COMMENT ON COLUMN digital_qa_ppt_finding.slide_id IS '异常所在 PPT 页面 ID';
COMMENT ON COLUMN digital_qa_ppt_finding.sequence_no IS '当前版本异常结果序号';
COMMENT ON COLUMN digital_qa_ppt_finding.chapter IS '目录章节';
COMMENT ON COLUMN digital_qa_ppt_finding.title IS '异常所属页面或章节标题';
COMMENT ON COLUMN digital_qa_ppt_finding.region_name IS '异常所在页面区域名称';
COMMENT ON COLUMN digital_qa_ppt_finding.table_no IS '异常所在表格编号';
COMMENT ON COLUMN digital_qa_ppt_finding.row_no IS '异常所在表格行号';
COMMENT ON COLUMN digital_qa_ppt_finding.source_text IS '命中规则的 PPT 原始文本';
COMMENT ON COLUMN digital_qa_ppt_finding.anomaly_keyword IS '命中的异常关键词';
COMMENT ON COLUMN digital_qa_ppt_finding.negation_keyword IS '命中的否定或消除关键词';
COMMENT ON COLUMN digital_qa_ppt_finding.auto_departments IS '系统自动分拣的部门 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_finding.owner_user_id IS '当前异常板块负责人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_finding.status IS '异常反馈状态，例如待反馈、已确认、已调整或未归属';
COMMENT ON COLUMN digital_qa_ppt_finding.content_fingerprint IS '用于跨版本匹配的内容指纹';
COMMENT ON COLUMN digital_qa_ppt_finding.version_relation IS '与上一版本的关系，例如 NEW、CONTINUED、CHANGED';
COMMENT ON COLUMN digital_qa_ppt_finding.created_at IS '异常结果生成时间';

COMMENT ON TABLE digital_qa_ppt_finding_feedback IS '异常结果的人工反馈和调整历史';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.id IS '反馈记录主键';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.finding_id IS '关联异常结果 ID';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.judgement IS '人工判定，例如确认异常、非异常或待确认';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.adjusted_departments IS '人工调整后的部门 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.explanation IS '反馈原因、部门调整说明或补充说明';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.user_id IS '反馈提交人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.created_at IS '反馈提交时间';

COMMENT ON TABLE digital_qa_ppt_detail_link IS 'PPT 标题对应的明细云文档链接，页面和邮件展示别名';
COMMENT ON COLUMN digital_qa_ppt_detail_link.id IS '明细链接主键';
COMMENT ON COLUMN digital_qa_ppt_detail_link.batch_id IS '所属材料批次 ID';
COMMENT ON COLUMN digital_qa_ppt_detail_link.alias_name IS '页面和邮件展示的明细别名';
COMMENT ON COLUMN digital_qa_ppt_detail_link.target_url IS '实际明细云文档地址';
COMMENT ON COLUMN digital_qa_ppt_detail_link.ppt_title IS '对应 PPT 标题';
COMMENT ON COLUMN digital_qa_ppt_detail_link.chapter IS '对应目录章节';
COMMENT ON COLUMN digital_qa_ppt_detail_link.page_no IS '对应 PPT 页码';
COMMENT ON COLUMN digital_qa_ppt_detail_link.enabled IS '明细链接是否启用';
COMMENT ON COLUMN digital_qa_ppt_detail_link.created_by IS '明细链接创建人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_detail_link.created_at IS '明细链接创建时间';
COMMENT ON COLUMN digital_qa_ppt_detail_link.updated_at IS '明细链接最后更新时间';

COMMENT ON TABLE digital_qa_ppt_mail_record IS 'PPT 异常分拣邮件预览、发送和收件人快照记录';
COMMENT ON COLUMN digital_qa_ppt_mail_record.id IS '邮件记录主键';
COMMENT ON COLUMN digital_qa_ppt_mail_record.version_id IS '所属稿件版本 ID';
COMMENT ON COLUMN digital_qa_ppt_mail_record.department IS '本次邮件对应的部门';
COMMENT ON COLUMN digital_qa_ppt_mail_record.subject IS '邮件主题';
COMMENT ON COLUMN digital_qa_ppt_mail_record.body IS '邮件正文 HTML 或文本内容';
COMMENT ON COLUMN digital_qa_ppt_mail_record.to_users IS '主送人员用户 ID JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_mail_record.cc_users IS '抄送人员用户 ID JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_mail_record.status IS '邮件状态，例如 PREVIEWED、SENT 或 FAILED';
COMMENT ON COLUMN digital_qa_ppt_mail_record.sent_by IS '邮件操作人用户 ID';
COMMENT ON COLUMN digital_qa_ppt_mail_record.sent_at IS '邮件实际发送时间';
COMMENT ON COLUMN digital_qa_ppt_mail_record.created_at IS '邮件记录创建时间';

CREATE TABLE digital_qa_ppt_keyword_config (
    id BIGSERIAL PRIMARY KEY,
    kind VARCHAR(32) NOT NULL,
    name VARCHAR(512) NOT NULL,
    target VARCHAR(2048) NOT NULL,
    upper_limit_ratio DOUBLE PRECISION,
    first_row INTEGER,
    last_row INTEGER,
    UNIQUE (kind, name)
);

COMMENT ON TABLE digital_qa_ppt_keyword_config IS '例会材料识别关键词配置';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.id IS '配置记录主键';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.kind IS '配置类型：部门关键词、页面范围、标题与板块或板块联系人';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.name IS '匹配键：部门关键词、页面标题或板块名称';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.target IS '映射目标：部门、识别模式、板块或以逗号分隔的联系人';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.upper_limit_ratio IS '上方表格分界线占页高的比例';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.first_row IS '参与识别的表格起始行，从 1 开始';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.last_row IS '参与识别的表格结束行，包含该行';

ALTER TABLE digital_qa_ppt_material_version
    DROP CONSTRAINT IF EXISTS digital_qa_ppt_material_version_batch_id_file_sha256_key;

INSERT INTO digital_qa_ppt_material_batch (name, created_by)
SELECT '例会材料', 'system'
WHERE NOT EXISTS (SELECT 1 FROM digital_qa_ppt_material_batch WHERE name = '例会材料');

UPDATE digital_qa_ppt_keyword_config
SET target = 'SKIP', upper_limit_ratio = NULL, first_row = NULL, last_row = NULL
WHERE kind = 'scope' AND target = 'REVIEW';

UPDATE digital_qa_ppt_slide
SET recognition_type = 'SKIP'
WHERE recognition_type = 'REVIEW';

ALTER TABLE digital_qa_ppt_slide ADD COLUMN assigned_section VARCHAR(512);
ALTER TABLE digital_qa_ppt_slide ADD COLUMN assigned_owner VARCHAR(255);
ALTER TABLE digital_qa_ppt_slide ADD COLUMN assignment_skipped BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN digital_qa_ppt_slide.assigned_section IS '当前材料版本中页面归属的板块名称';
COMMENT ON COLUMN digital_qa_ppt_slide.assignment_skipped IS '是否将该页面排除在事项分派之外';

ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN created_at TIMESTAMP;
ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN updated_at TIMESTAMP;
ALTER TABLE digital_qa_ppt_keyword_config ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP;
COMMENT ON COLUMN digital_qa_ppt_keyword_config.created_at IS '配置首次保存的时间';

UPDATE digital_qa_ppt_keyword_config
SET created_at = COALESCE(created_at, updated_at, CURRENT_TIMESTAMP),
    updated_at = COALESCE(updated_at, CURRENT_TIMESTAMP)
WHERE created_at IS NULL OR updated_at IS NULL;

ALTER TABLE digital_qa_ppt_material_version ADD COLUMN analyzed_at TIMESTAMP;
COMMENT ON COLUMN digital_qa_ppt_material_version.analyzed_at IS '该稿件版本完成分析的时间';

CREATE TABLE digital_qa_ppt_feedback_notice (
    version_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_version(id),
    finding_id BIGINT NOT NULL REFERENCES digital_qa_ppt_finding(id),
    recipient VARCHAR(255) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    PRIMARY KEY (version_id, finding_id, recipient, kind)
);

ALTER TABLE digital_qa_ppt_feedback_notice ADD COLUMN subject VARCHAR(255);
ALTER TABLE digital_qa_ppt_feedback_notice ADD COLUMN body TEXT;

COMMENT ON COLUMN digital_qa_ppt_material_version.file_sha256 IS '上传文件的 SHA-256 哈希';

ALTER TABLE digital_qa_ppt_feedback_notice ADD COLUMN notified_at TIMESTAMP;
ALTER TABLE digital_qa_ppt_feedback_notice ALTER COLUMN notified_at SET DEFAULT CURRENT_TIMESTAMP;

COMMENT ON TABLE digital_qa_ppt_feedback_notice IS '例会材料事项的待反馈和已消除通知记录，用于通知追踪和去重';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.version_id IS '通知关联的稿件版本 ID';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.finding_id IS '通知关联的异常事项 ID';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.recipient IS '通知接收人的统一认证号';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.kind IS '事项通知类别，包括待反馈和已消除';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.subject IS '发送时使用的通知主题';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.body IS '发送时使用的通知正文';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.notified_at IS '该次事项通知的记录时间';

-- 配置每个标题在各部门的经办人。同一标题和部门可配置多位经办人。
CREATE TABLE digital_qa_ppt_title_handler (
    title VARCHAR(512) NOT NULL,
    department VARCHAR(255) NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    PRIMARY KEY (title, department, user_id)
);
COMMENT ON TABLE digital_qa_ppt_title_handler IS '例会材料标题经办人配置表，按页面标题和部门维护一位或多位经办人';
COMMENT ON COLUMN digital_qa_ppt_title_handler.title IS '标题配置中的页面标题';
COMMENT ON COLUMN digital_qa_ppt_title_handler.department IS '经办人对应的部门，用于匹配识别出的异常部门';
COMMENT ON COLUMN digital_qa_ppt_title_handler.user_id IS '经办人的用户 ID，用于通知和分配反馈权限';

-- 新识别的异常按部门保存。同一部门的多位经办人共用该条异常的反馈状态。
ALTER TABLE digital_qa_ppt_finding ADD COLUMN feedback_department VARCHAR(255);
COMMENT ON COLUMN digital_qa_ppt_finding.feedback_department IS '异常对应的反馈部门，迁移前的历史异常留空';

-- 保存每条异常当时分配的经办人，避免标题配置变化影响已分配的反馈事项。
CREATE TABLE digital_qa_ppt_finding_handler (
    finding_id BIGINT NOT NULL REFERENCES digital_qa_ppt_finding(id) ON DELETE CASCADE,
    user_id VARCHAR(255) NOT NULL,
    PRIMARY KEY (finding_id, user_id)
);
COMMENT ON TABLE digital_qa_ppt_finding_handler IS '例会材料异常经办人分配表，记录每条异常的经办人，用于通知和反馈权限校验';
COMMENT ON COLUMN digital_qa_ppt_finding_handler.finding_id IS '异常记录 ID，同一异常下的经办人共用反馈状态';
COMMENT ON COLUMN digital_qa_ppt_finding_handler.user_id IS '已分配经办人的用户 ID';

-- 按用户查询待反馈事项时使用此索引。
CREATE INDEX idx_ppt_finding_handler_user ON digital_qa_ppt_finding_handler(user_id, finding_id);

-- 汇总历史异常的单一负责人和新异常的多位经办人，供通知、权限和反馈记录查询。
CREATE VIEW digital_qa_ppt_finding_recipient AS
SELECT id AS finding_id, owner_user_id AS user_id
FROM digital_qa_ppt_finding WHERE owner_user_id IS NOT NULL
UNION
SELECT finding_id, user_id FROM digital_qa_ppt_finding_handler;

COMMENT ON VIEW digital_qa_ppt_finding_recipient IS '例会材料异常接收人，包含历史负责人和新分配的经办人';
COMMENT ON COLUMN digital_qa_ppt_finding_recipient.finding_id IS '异常记录 ID';
COMMENT ON COLUMN digital_qa_ppt_finding_recipient.user_id IS '收到通知并可提交反馈的用户 ID';

UPDATE digital_qa_ppt_keyword_config SET updated_at=COALESCE(created_at,CURRENT_TIMESTAMP) WHERE updated_at IS NULL;
ALTER TABLE digital_qa_ppt_keyword_config ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP;
COMMENT ON COLUMN digital_qa_ppt_keyword_config.updated_at IS '配置最近一次编辑的时间，新建时记录首次保存时间';

-- 每个版本优先继承同批次中最近一次有反馈的同标题事项。
CREATE VIEW digital_qa_ppt_feedback_to_inherit AS
WITH inherit_findings AS (
    SELECT f.id, f.version_id, v.batch_id, v.version_no, v.status AS version_status,
           f.chapter, f.feedback_department,
           regexp_replace(
               regexp_replace(COALESCE(f.title, ''),
                   replace('^[~s　]*([0-9]+(([.．][0-9]+)+[.．、~s　]*|[.．、~s　]+))?', '~', chr(92)), ''),
               replace('[~s　]+$', '~', chr(92)), ''
           ) AS title_key
    FROM digital_qa_ppt_finding f
    JOIN digital_qa_ppt_material_version v ON v.id=f.version_id
), inherit_matches AS (
    SELECT f.id AS finding_id, f.version_id, p.id AS prior_id, p.version_id AS prior_version_id, p.version_no,
           DENSE_RANK() OVER (PARTITION BY f.id, p.version_id
               ORDER BY CASE WHEN f.chapter=p.chapter THEN 0 ELSE 1 END) AS preference
    FROM inherit_findings f
    JOIN inherit_findings p ON p.batch_id=f.batch_id AND p.version_no<f.version_no
        AND p.version_status='ANALYZED' AND p.title_key=f.title_key
        AND (f.feedback_department=p.feedback_department OR (f.feedback_department IS NULL AND p.feedback_department IS NULL)
             OR (p.feedback_department IS NULL AND EXISTS (
                 SELECT 1 FROM digital_qa_ppt_finding_recipient prior_recipient
                 JOIN digital_qa_ppt_finding_recipient current_recipient ON current_recipient.user_id=prior_recipient.user_id
                 WHERE prior_recipient.finding_id=p.id AND current_recipient.finding_id=f.id
             )))
    WHERE length(f.title_key) > 0
), inherit_candidates AS (
    SELECT inherit_matches.*,
           COUNT(*) OVER (PARTITION BY finding_id, prior_version_id) AS candidate_count,
           COUNT(*) OVER (PARTITION BY prior_id, version_id) AS destination_count
    FROM inherit_matches WHERE preference=1
), inherit_notes AS (
    SELECT c.finding_id, c.version_id, r.judgement, r.adjusted_departments, r.explanation, r.user_id, r.created_at,
           ROW_NUMBER() OVER (PARTITION BY c.finding_id ORDER BY c.version_no DESC, r.id DESC) AS priority
    FROM inherit_candidates c
    JOIN digital_qa_ppt_finding_feedback r ON r.finding_id=c.prior_id
    WHERE c.candidate_count=1 AND c.destination_count=1
      AND EXISTS (SELECT 1 FROM digital_qa_ppt_finding_recipient h WHERE h.finding_id=c.finding_id)
      AND NOT EXISTS (SELECT 1 FROM digital_qa_ppt_finding_feedback own WHERE own.finding_id=c.finding_id)
)
SELECT finding_id, version_id, judgement, adjusted_departments, explanation, user_id, created_at
FROM inherit_notes WHERE priority=1;

CREATE TABLE digital_qa_ppt_title_detail_link (
    title VARCHAR(512) NOT NULL,
    detail_no INTEGER NOT NULL,
    link_no INTEGER NOT NULL,
    detail_name VARCHAR(255) NOT NULL,
    link_name VARCHAR(255) NOT NULL,
    url VARCHAR(2048) NOT NULL,
    PRIMARY KEY (title, detail_no, link_no)
);

COMMENT ON TABLE digital_qa_ppt_title_detail_link IS '例会材料标题明细链接配置表，每个标题可配置多组明细，每组明细可配置多个链接';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.title IS '标题配置中的页面标题';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.detail_no IS '明细组在同一标题下的显示顺序，从 0 开始';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.link_no IS '链接在同一明细组下的显示顺序，从 0 开始';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.detail_name IS '反馈详情中显示的明细组名称';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.link_name IS '反馈详情中显示的链接名称';
COMMENT ON COLUMN digital_qa_ppt_title_detail_link.url IS '链接的完整 HTTP 或 HTTPS 地址';

ALTER TABLE digital_qa_ppt_finding ADD COLUMN assignment_revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE digital_qa_ppt_finding_feedback ADD COLUMN assignment_revision INTEGER NOT NULL DEFAULT 0;
ALTER TABLE digital_qa_ppt_feedback_notice ADD COLUMN assignment_revision INTEGER NOT NULL DEFAULT 0;
COMMENT ON COLUMN digital_qa_ppt_finding.assignment_revision IS '事项当前的部门归属修订号，初始为 0，每次更换反馈部门时递增';
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.assignment_revision IS '提交反馈时事项的部门归属修订号，用于区分转部门前后的反馈历史';
COMMENT ON COLUMN digital_qa_ppt_feedback_notice.assignment_revision IS '通知对应的部门归属修订号，用于按归属去重，待反馈通知取事项当前修订号，已消除通知固定为 0';

ALTER TABLE digital_qa_ppt_feedback_notice
    DROP CONSTRAINT digital_qa_ppt_feedback_notice_pkey;
ALTER TABLE digital_qa_ppt_feedback_notice
    ADD PRIMARY KEY (version_id, finding_id, recipient, kind, assignment_revision);

CREATE INDEX idx_ppt_feedback_finding_revision
    ON digital_qa_ppt_finding_feedback(finding_id, assignment_revision, id);

CREATE TABLE digital_qa_ppt_assignment_change (
    id BIGSERIAL PRIMARY KEY,
    finding_id BIGINT NOT NULL REFERENCES digital_qa_ppt_finding(id),
    assignment_revision INTEGER NOT NULL,
    previous_department VARCHAR(255),
    department VARCHAR(255) NOT NULL,
    previous_handlers TEXT NOT NULL,
    handlers TEXT NOT NULL,
    changed_by VARCHAR(128) NOT NULL,
    changed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE digital_qa_ppt_assignment_change IS '例会材料事项归属调整记录，记录手动补建、部门变更和经办人变更';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.id IS '归属调整记录主键';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.finding_id IS '被调整或补建的例会材料事项 ID';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.assignment_revision IS '调整后的部门归属修订号，仅更换经办人时沿用原修订号';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.previous_department IS '调整前的反馈部门，补建事项或原归属不明确时为空';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.department IS '调整后的反馈部门';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.previous_handlers IS '调整前的经办人统一认证号 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.handlers IS '调整后的经办人统一认证号 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.changed_by IS '执行调整或补建的登录用户统一认证号';
COMMENT ON COLUMN digital_qa_ppt_assignment_change.changed_at IS '调整或补建记录写入时间';

CREATE INDEX idx_ppt_assignment_change_finding_revision
    ON digital_qa_ppt_assignment_change(finding_id, assignment_revision);

CREATE TABLE IF NOT EXISTS digital_qa_ppt_report_notification (
    department TEXT PRIMARY KEY,
    recipients_to TEXT NOT NULL,
    recipients_cc TEXT NOT NULL
);

COMMENT ON TABLE digital_qa_ppt_report_notification IS '例会材料报告通知配置，按部门保存详情页手动通知的默认名单';
COMMENT ON COLUMN digital_qa_ppt_report_notification.department IS '配置所属部门名称，每个部门一条配置';
COMMENT ON COLUMN digital_qa_ppt_report_notification.recipients_to IS '默认收件人（TO）的统一认证号，按顺序存为 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_report_notification.recipients_cc IS '默认抄送人（CC）的统一认证号，按顺序存为 JSON 数组';

-- ===== V20261119.1__ppt_assignment_notifications_and_feedback_supervision.sql =====
-- 合并事项分派通知、反馈督办及督办人启停迁移，兼容已执行部分旧脚本的环境。

-- 分派通知与分派变更同事务落库，每次变更、每位新增经办人一条。
CREATE TABLE IF NOT EXISTS digital_qa_ppt_assignment_notice (
    event_id VARCHAR(36) NOT NULL,
    version_id BIGINT NOT NULL REFERENCES digital_qa_ppt_material_version(id) ON DELETE CASCADE,
    finding_id BIGINT NOT NULL REFERENCES digital_qa_ppt_finding(id) ON DELETE CASCADE,
    recipient VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    attempted_at TIMESTAMP,
    sent_at TIMESTAMP,
    PRIMARY KEY(event_id, recipient)
);
COMMENT ON TABLE digital_qa_ppt_assignment_notice IS '例会材料事项分派通知任务，按分派变更事件和新增经办人分别记录';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.event_id IS '分派变更事件标识，同一次变更产生的通知共用此标识';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.version_id IS '事项关联的材料版本 ID';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.finding_id IS '通知对应的反馈事项 ID';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.recipient IS '新增经办人的统一认证号，与事件标识共同组成主键';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.status IS '任务状态：PENDING 待发送、FAILED 发送失败待重试、SENT 已发送、CANCELLED 已取消';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.attempts IS '任务处理次数，包含发送、重试和取消处理';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.created_at IS '通知任务创建时间';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.attempted_at IS '最近一次任务处理时间，用于控制失败重试间隔';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.sent_at IS '通知发送成功时间，未发送成功时为空';

CREATE INDEX IF NOT EXISTS idx_ppt_assignment_notice_pending ON digital_qa_ppt_assignment_notice(status, attempted_at);

DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_finding ADD COLUMN deleted_by VARCHAR(128);
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
    BEGIN
        ALTER TABLE digital_qa_ppt_finding ADD COLUMN deleted_at TIMESTAMP;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
    BEGIN
        ALTER TABLE digital_qa_ppt_finding ADD COLUMN deleted_previous_status VARCHAR(64);
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
END $$;
COMMENT ON COLUMN digital_qa_ppt_finding.deleted_by IS '执行事项删除的用户统一认证号，未删除时为空';
COMMENT ON COLUMN digital_qa_ppt_finding.deleted_at IS '事项删除时间，未删除时为空';
COMMENT ON COLUMN digital_qa_ppt_finding.deleted_previous_status IS '事项删除前的办理状态，未删除时为空';

-- 反馈督办配置与催办留痕。
CREATE TABLE IF NOT EXISTS digital_qa_ppt_feedback_supervisors (
    config_id INTEGER PRIMARY KEY CHECK (config_id = 1),
    user_ids TEXT NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE digital_qa_ppt_feedback_supervisors IS '例会材料首次待反馈通知和逾期催办邮件的全局督办人配置';
COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.config_id IS '配置主键，固定为 1';
COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.user_ids IS '督办人统一认证号 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.updated_by IS '最后修改配置的用户统一认证号';
COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.updated_at IS '最后修改配置的时间';

DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_feedback_supervisors ADD COLUMN disabled_user_ids TEXT NOT NULL DEFAULT '[]';
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
END $$;
COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.disabled_user_ids IS '已禁用的督办人统一认证号 JSON 数组，保留在名单中但不接收督办抄送';

INSERT INTO digital_qa_ppt_feedback_supervisors(config_id,user_ids,updated_by)
SELECT 1,'[]','SYSTEM'
WHERE NOT EXISTS (SELECT 1 FROM digital_qa_ppt_feedback_supervisors WHERE config_id=1);

DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_finding ADD COLUMN first_feedback_notified_at TIMESTAMP;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
    BEGIN
        ALTER TABLE digital_qa_ppt_finding ADD COLUMN last_feedback_reminded_at TIMESTAMP;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
END $$;
COMMENT ON COLUMN digital_qa_ppt_finding.first_feedback_notified_at IS '首次成功通知经办人的时间（北京时间），据此计算反馈期限';
COMMENT ON COLUMN digital_qa_ppt_finding.last_feedback_reminded_at IS '最近一次逾期催办成功时间（北京时间）';
CREATE INDEX IF NOT EXISTS idx_ppt_feedback_reminder_due ON digital_qa_ppt_finding (status, first_feedback_notified_at);

DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_mail_record ADD COLUMN reminder_finding_ids TEXT;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
END $$;
COMMENT ON COLUMN digital_qa_ppt_mail_record.reminder_finding_ids IS '本次逾期催办覆盖的事项 ID JSON 数组，其他邮件为空';

-- 已经通知过的待反馈事项沿用原首发时间。
UPDATE digital_qa_ppt_finding f
SET first_feedback_notified_at = history.first_sent_at
FROM (
    SELECT finding_id, MIN(sent_at) AS first_sent_at
    FROM (
        SELECT finding_id, notified_at AS sent_at FROM digital_qa_ppt_feedback_notice WHERE kind = 'PENDING'
        UNION ALL
        SELECT finding_id, sent_at FROM digital_qa_ppt_assignment_notice WHERE status = 'SENT'
    ) notices
    GROUP BY finding_id
) history
WHERE f.id = history.finding_id
  AND f.status = 'PENDING_FEEDBACK'
  AND f.first_feedback_notified_at IS NULL;

-- ===== V20261119.2__ppt_title_scan_rules.sql =====
CREATE TABLE IF NOT EXISTS digital_qa_ppt_scan_rule (
    title VARCHAR(512) NOT NULL,
    name VARCHAR(255) NOT NULL,
    keywords TEXT NOT NULL,
    mode VARCHAR(64) NOT NULL,
    upper_limit_ratio DOUBLE PRECISION,
    first_row INTEGER,
    last_row INTEGER,
    PRIMARY KEY (title, name)
);
COMMENT ON TABLE digital_qa_ppt_scan_rule IS '标题下的关键词扫描规则，关键词按行保存且全部命中';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.title IS '关联的页面标题，与规则名称共同组成主键';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.name IS '同一标题下唯一的扫描规则名称';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.keywords IS '页面特征关键词，每行一个；从整页正文和表格中匹配，忽略空白及英文大小写，全部包含才命中';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.mode IS '扫描方式：FULL 全量识别，TEXT_ONLY 仅文字，UPPER_TABLE_ONLY 仅上方表格，NO_SCAN 全不扫';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.upper_limit_ratio IS '表格顶边位置相对页高的分界线比例，取值大于 0 且不超过 1；仅上方表格模式有效，空值默认 0.5';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.first_row IS '表格扫描起始行，行号从 1 开始；仅上方表格模式有效，空值默认第 1 行';
COMMENT ON COLUMN digital_qa_ppt_scan_rule.last_row IS '表格扫描结束行，包含该行且不得小于起始行；仅上方表格模式有效，空值表示扫描到末行';

-- ===== V20261119.3__ppt_multiple_board_contacts.sql =====
ALTER TABLE digital_qa_ppt_slide ALTER COLUMN assigned_owner TYPE VARCHAR(2048);
COMMENT ON COLUMN digital_qa_ppt_slide.assigned_owner IS '当前材料版本的板块联系人认证号快照，多个认证号以英文逗号分隔';

-- ===== V20261120.1__ppt_feedback_supervisor_departments.sql =====
-- 旧名单保留，只有明确配置督办部门后才参与邮件抄送。
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'digital_qa_ppt_feedback_supervisors'
            AND column_name = 'department_assignments'
    ) THEN
        ALTER TABLE digital_qa_ppt_feedback_supervisors
            ADD COLUMN department_assignments TEXT NOT NULL DEFAULT '{}';
    END IF;
END $$;

COMMENT ON COLUMN digital_qa_ppt_feedback_supervisors.department_assignments
    IS '按统一认证号配置的督办部门 JSON 对象，未配置的人员不抄送';

-- ===== V20261122.1__ppt_material_ignore_rules.sql =====
ALTER TABLE digital_qa_ppt_material_batch ADD COLUMN IF NOT EXISTS material_type VARCHAR(512);
COMMENT ON COLUMN digital_qa_ppt_material_batch.material_type IS '材料类型名称，用于匹配材料类型忽略规则';

CREATE TABLE IF NOT EXISTS digital_qa_ppt_material_ignore_rule (
    id BIGSERIAL PRIMARY KEY,
    material_type VARCHAR(512) NOT NULL,
    rule_type VARCHAR(32) NOT NULL,
    rule_value VARCHAR(512) NOT NULL,
    rule_scope VARCHAR(32) NOT NULL DEFAULT 'PAGE',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_ppt_material_ignore_rule UNIQUE(material_type, rule_type, rule_value, rule_scope)
);

COMMENT ON TABLE digital_qa_ppt_material_ignore_rule IS '例会材料类型对应的页面忽略规则';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.id IS '忽略规则主键';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.material_type IS '关联的材料类型名称';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.rule_type IS '规则类型，KEYWORD表示关键词，CHAPTER表示章节编号';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.rule_value IS '关键词文本或章节编号';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.rule_scope IS '忽略范围，PAGE表示当前页，SECTION表示整个章节';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.enabled IS '是否启用规则';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.created_at IS '创建时间';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.updated_at IS '更新时间';

-- ===== V20261123.1__ppt_assignment_notice_and_feedback_reminder_settings.sql =====
ALTER TABLE digital_qa_ppt_assignment_notice
    ADD COLUMN IF NOT EXISTS previous_department VARCHAR(255),
    ADD COLUMN IF NOT EXISTS previous_handlers TEXT;

COMMENT ON TABLE digital_qa_ppt_assignment_notice IS '例会材料事项分派通知任务，按分派变更事件和新增经办人分别记录';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.previous_department IS '调整前的事项责任部门，原归属为空或历史任务未记录时为空';
COMMENT ON COLUMN digital_qa_ppt_assignment_notice.previous_handlers IS '调整前的经办人统一认证号 JSON 数组，历史任务未记录时为空';

CREATE TABLE IF NOT EXISTS digital_qa_ppt_feedback_reminder_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    enabled BOOLEAN NOT NULL,
    cutoff VARCHAR(5) NOT NULL,
    interval_minutes INTEGER NOT NULL DEFAULT 60 CHECK (interval_minutes > 0)
);

COMMENT ON TABLE digital_qa_ppt_feedback_reminder_settings IS '例会材料反馈逾期提醒的全局配置';
COMMENT ON COLUMN digital_qa_ppt_feedback_reminder_settings.id IS '单条全局配置记录的固定主键，值为 1';
COMMENT ON COLUMN digital_qa_ppt_feedback_reminder_settings.enabled IS '是否开启自动逾期提醒';
COMMENT ON COLUMN digital_qa_ppt_feedback_reminder_settings.cutoff IS '每日提醒截止时间，按北京时间 HH:mm 保存，到达该时间即停止发送';
COMMENT ON COLUMN digital_qa_ppt_feedback_reminder_settings.interval_minutes IS '首次通知后及两次逾期提醒之间的最短间隔，单位为分钟';

INSERT INTO digital_qa_ppt_feedback_reminder_settings(id, enabled, cutoff, interval_minutes)
SELECT 1, TRUE, '18:00', 60
WHERE NOT EXISTS (
    SELECT 1 FROM digital_qa_ppt_feedback_reminder_settings WHERE id = 1
);

-- ===== V20261123.2__ppt_material_type_reminder_settings.sql =====
ALTER TABLE digital_qa_ppt_keyword_config
    ADD COLUMN IF NOT EXISTS reminder_enabled BOOLEAN,
    ADD COLUMN IF NOT EXISTS reminder_cutoff VARCHAR(5),
    ADD COLUMN IF NOT EXISTS reminder_interval_minutes INTEGER CHECK (reminder_interval_minutes > 0);

COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_enabled IS '材料类型是否开启自动逾期提醒，空值沿用默认配置';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_cutoff IS '材料类型每日提醒截止时间，北京时间 HH:mm，空值沿用默认配置';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_interval_minutes IS '材料类型逾期提醒间隔，单位分钟，空值沿用默认配置';

-- ===== V20261123.3__ppt_material_type_weekly_reminder_window.sql =====
DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_keyword_config
            ADD COLUMN reminder_weekly_start_minute INTEGER
                CHECK (reminder_weekly_start_minute BETWEEN 0 AND 10079);
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;

    BEGIN
        ALTER TABLE digital_qa_ppt_keyword_config
            ADD COLUMN reminder_weekly_end_minute INTEGER
                CHECK (reminder_weekly_end_minute BETWEEN 0 AND 10079);
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;
END;
$$;

COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_weekly_start_minute IS '每周提醒开始时间，北京时间周一 00:00 起算的分钟数，空值表示每日模式';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_weekly_end_minute IS '每周提醒结束时间，北京时间周一 00:00 起算的分钟数，小于开始时跨周';

-- ===== V20261123.5__ppt_feedback_deadline.sql =====
ALTER TABLE digital_qa_ppt_finding ADD COLUMN IF NOT EXISTS feedback_deadline_at TIMESTAMP;

COMMENT ON COLUMN digital_qa_ppt_finding.feedback_deadline_at IS '首次待反馈通知约定的反馈截止时间（北京时间），用于催复通知判断是否逾期';

-- ===== V20261125.1__ppt_finding_multiple_keywords.sql =====
ALTER TABLE digital_qa_ppt_finding ALTER COLUMN anomaly_keyword TYPE TEXT;
COMMENT ON COLUMN digital_qa_ppt_finding.anomaly_keyword IS '例会材料关注事项命中的异常关键词，可记录多个关键词';

-- ===== V20261126.1__ppt_notification_switch_and_reminder_windows.sql =====
DO $$
BEGIN
    ALTER TABLE digital_qa_ppt_keyword_config
        ADD COLUMN notification_enabled BOOLEAN NOT NULL DEFAULT TRUE;
EXCEPTION WHEN duplicate_column THEN NULL;
END;
$$;

COMMENT ON COLUMN digital_qa_ppt_keyword_config.notification_enabled IS '例会类型通知总开关，控制该类型的自动和手动邮件';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_cutoff IS '旧版每日通知截止时间，北京时间 HH:mm，未设置新时段及星期时段时生效';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_weekly_start_minute IS '旧版星期通知时段的开始时间，北京时间周一 00:00 起算，未设置新时段时生效';
COMMENT ON COLUMN digital_qa_ppt_keyword_config.reminder_weekly_end_minute IS '旧版星期通知时段的结束时间，跨到下一周时以当周结束为截止，未设置新时段时生效';

CREATE TABLE IF NOT EXISTS digital_qa_ppt_reminder_window (
    config_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id) ON DELETE CASCADE,
    daily BOOLEAN NOT NULL,
    start_minute INTEGER NOT NULL,
    end_minute INTEGER NOT NULL,
    PRIMARY KEY (config_id, daily, start_minute, end_minute),
    CHECK (start_minute >= 0 AND start_minute < CASE WHEN daily THEN 1440 ELSE 10080 END),
    CHECK (end_minute >= 0 AND end_minute < CASE WHEN daily THEN 1440 ELSE 10080 END),
    CHECK (start_minute <> end_minute)
);

COMMENT ON TABLE digital_qa_ppt_reminder_window IS '例会类型的自动和手动通知发送时段，仅对报告上传当周生效';
COMMENT ON COLUMN digital_qa_ppt_reminder_window.config_id IS '所属例会类型配置 ID';
COMMENT ON COLUMN digital_qa_ppt_reminder_window.daily IS '是否按上传当周每天的相同时段配置，否表示按上传当周星期配置';
COMMENT ON COLUMN digital_qa_ppt_reminder_window.start_minute IS '北京时间起算的开始分钟，含该分钟，每日起点为零点，每周起点为周一零点';
COMMENT ON COLUMN digital_qa_ppt_reminder_window.end_minute IS '北京时间起算的结束分钟，不含该分钟，跨到下一周的时段以当周结束为截止';

-- ===== V20261127.1__ppt_department_settings_and_feedback.sql =====
-- 部门关键词可分别关联经办人和适用材料类型。
CREATE TABLE digital_qa_ppt_department_keyword_handler (
    config_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id) ON DELETE CASCADE,
    user_id VARCHAR(128),
    material_type_id BIGINT REFERENCES digital_qa_ppt_keyword_config(id),
    CONSTRAINT chk_ppt_keyword_handler_or_type CHECK (
        (user_id IS NOT NULL AND material_type_id IS NULL)
        OR (user_id IS NULL AND material_type_id IS NOT NULL)
    ),
    CONSTRAINT uk_ppt_keyword_handler UNIQUE (config_id, user_id),
    CONSTRAINT uk_ppt_keyword_material_type UNIQUE (config_id, material_type_id)
);

CREATE INDEX idx_ppt_keyword_material_type
    ON digital_qa_ppt_department_keyword_handler(material_type_id);

COMMENT ON TABLE digital_qa_ppt_department_keyword_handler IS '例会材料部门关键词的经办人和适用材料类型关联，每行保存一种关联';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.config_id IS '部门关键词配置主键，对应关键词及目标部门';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.user_id IS '关键词指定经办人的统一认证号，材料类型关联行为空';
COMMENT ON COLUMN digital_qa_ppt_department_keyword_handler.material_type_id IS '适用材料类型配置主键，经办人关联行为空。部门关键词按显式关联的材料类型参与识别';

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

ALTER TABLE digital_qa_ppt_material_ignore_rule ALTER COLUMN material_type DROP NOT NULL;

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD COLUMN department VARCHAR(512);

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD CONSTRAINT chk_ppt_ignore_rule_owner CHECK (
    (material_type IS NOT NULL AND department IS NULL)
    OR (material_type IS NULL AND department IS NOT NULL)
);

ALTER TABLE digital_qa_ppt_material_ignore_rule ADD CONSTRAINT uq_ppt_department_ignore_rule
    UNIQUE (department, rule_type, rule_value, rule_scope);

COMMENT ON TABLE digital_qa_ppt_material_ignore_rule IS '例会材料类型或部门对应的页面和章节忽略规则';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.material_type IS '关联的材料类型名称，部门忽略规则为空';
COMMENT ON COLUMN digital_qa_ppt_material_ignore_rule.department IS '关联的部门名称，仅对该部门应用规则，材料类型忽略规则为空';

-- 按材料类型和部门维护配置，迁移前的共享通知名单暂时保留空类型。
CREATE TABLE digital_qa_ppt_department_settings (
    material_type_id BIGINT NOT NULL REFERENCES digital_qa_ppt_keyword_config(id),
    department TEXT NOT NULL,
    supervisor_ids TEXT NOT NULL DEFAULT '[]',
    custom_rules BOOLEAN NOT NULL DEFAULT FALSE,
    ignore_rules TEXT NOT NULL DEFAULT '[]',
    keyword_handlers BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (material_type_id, department)
);

COMMENT ON TABLE digital_qa_ppt_department_settings IS '按材料类型和部门保存例会材料的督办、忽略规则和关键词经办人设置';
COMMENT ON COLUMN digital_qa_ppt_department_settings.material_type_id IS '材料类型配置主键';
COMMENT ON COLUMN digital_qa_ppt_department_settings.department IS '设置所属部门的名称';
COMMENT ON COLUMN digital_qa_ppt_department_settings.supervisor_ids IS '督办人的统一认证号，保存为 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_department_settings.custom_rules IS '该部门是否使用独立的忽略规则';
COMMENT ON COLUMN digital_qa_ppt_department_settings.ignore_rules IS '部门独立忽略规则，保存为 JSON 数组';
COMMENT ON COLUMN digital_qa_ppt_department_settings.keyword_handlers IS '该部门是否启用关键词指定经办人';

ALTER TABLE digital_qa_ppt_report_notification
    ADD COLUMN material_type_id BIGINT REFERENCES digital_qa_ppt_keyword_config(id);

ALTER TABLE digital_qa_ppt_report_notification
    DROP CONSTRAINT digital_qa_ppt_report_notification_pkey;

ALTER TABLE digital_qa_ppt_report_notification
    ADD CONSTRAINT uq_ppt_report_notification_type_department UNIQUE (material_type_id, department);

COMMENT ON COLUMN digital_qa_ppt_report_notification.department IS '配置所属部门名称，与材料类型共同确定通知名单';

-- 将共享通知名单按现有材料类型初始化，保留此前维护的独立名单。
INSERT INTO digital_qa_ppt_report_notification (material_type_id, department, recipients_to, recipients_cc)
SELECT t.id, n.department, n.recipients_to, n.recipients_cc
FROM digital_qa_ppt_report_notification n
CROSS JOIN digital_qa_ppt_keyword_config t
WHERE n.material_type_id IS NULL AND t.kind = 'material-type'
  AND NOT EXISTS (
      SELECT 1 FROM digital_qa_ppt_report_notification current_config
      WHERE current_config.material_type_id = t.id AND current_config.department = n.department
  );

-- 部门配置同时包含督办人、独立忽略规则和关键词经办人开关。
WITH supervisor_accounts AS (
    SELECT department_assignments::json AS assignments,
           json_object_keys(department_assignments::json) AS user_id
    FROM digital_qa_ppt_feedback_supervisors
    WHERE config_id = 1
),
expanded_supervisor_departments AS (
    SELECT user_id,
           json_array_elements_text(json_extract_path(assignments, user_id)) AS department
    FROM supervisor_accounts
),
supervisor_departments AS (
    SELECT DISTINCT user_id, department
    FROM expanded_supervisor_departments
    WHERE length(trim(department)) > 0
),
supervisors AS (
    SELECT department, json_agg(user_id ORDER BY user_id)::text AS supervisor_ids
    FROM supervisor_departments
    GROUP BY department
),
department_rules AS (
    SELECT department, rule_type AS "ruleType", rule_value AS "ruleValue", rule_scope AS "ruleScope", enabled
    FROM digital_qa_ppt_material_ignore_rule
    WHERE department IS NOT NULL
),
rules AS (
    SELECT department, json_agg(row_to_json(r) ORDER BY "ruleType", "ruleValue", "ruleScope")::text AS ignore_rules
    FROM department_rules r
    WHERE "ruleType" <> 'OVERRIDE'
    GROUP BY department
),
keyword_departments AS (
    SELECT name AS department
    FROM digital_qa_ppt_keyword_config
    WHERE kind = 'department-keyword-handlers'
),
departments AS (
    SELECT department FROM supervisors
    UNION SELECT department FROM department_rules
    UNION SELECT department FROM keyword_departments
)
INSERT INTO digital_qa_ppt_department_settings
    (material_type_id, department, supervisor_ids, custom_rules, ignore_rules, keyword_handlers)
SELECT t.id, d.department, COALESCE(s.supervisor_ids, '[]'),
       EXISTS (SELECT 1 FROM department_rules r WHERE r.department = d.department),
       COALESCE(r.ignore_rules, '[]'), k.department IS NOT NULL
FROM departments d
CROSS JOIN digital_qa_ppt_keyword_config t
LEFT JOIN supervisors s ON s.department = d.department
LEFT JOIN rules r ON r.department = d.department
LEFT JOIN keyword_departments k ON k.department = d.department
WHERE t.kind = 'material-type'
  AND NOT EXISTS (
      SELECT 1 FROM digital_qa_ppt_department_settings current_config
      WHERE current_config.material_type_id = t.id AND current_config.department = d.department
  );

-- 没有材料类型的安装保留原始记录，供后续补录归属。
DELETE FROM digital_qa_ppt_report_notification
WHERE material_type_id IS NULL
  AND EXISTS (SELECT 1 FROM digital_qa_ppt_keyword_config WHERE kind = 'material-type');

COMMENT ON TABLE digital_qa_ppt_report_notification IS '按材料类型和部门保存报告默认通知名单';
COMMENT ON COLUMN digital_qa_ppt_report_notification.material_type_id IS '材料类型配置 ID，空值仅用于保留尚未迁移的旧数据';

ALTER TABLE digital_qa_ppt_finding_feedback ADD COLUMN IF NOT EXISTS handler_feedback TEXT;
COMMENT ON COLUMN digital_qa_ppt_finding_feedback.handler_feedback IS '该次反馈修订的经办人分栏说明及截图引用，按经办人认证号索引；空键用于未分派事项，NULL 表示历史共享反馈';

-- ===== V20261130.1__ppt_shared_config_material_types.sql =====
ALTER TABLE digital_qa_ppt_keyword_config ADD COLUMN shared_group_id VARCHAR(36);
COMMENT ON COLUMN digital_qa_ppt_keyword_config.shared_group_id IS '共享板块或标题的组标识，记录在板块定义或标题归属行上；为空表示独立配置';

ALTER TABLE digital_qa_ppt_report_notification ADD COLUMN shared_group_id VARCHAR(36);
COMMENT ON COLUMN digital_qa_ppt_report_notification.shared_group_id IS '同一部门跨材料类型共享报告通知配置的组标识，为空表示独立配置';

-- ===== V20261130.2__ppt_notification_types.sql =====
ALTER TABLE digital_qa_ppt_mail_record
    ADD COLUMN notification_type VARCHAR(32);

COMMENT ON COLUMN digital_qa_ppt_mail_record.notification_type IS
    '通知类型：FEEDBACK_REQUEST 待反馈通知（含材料更新），ASSIGNMENT_CHANGE 经办人调整，OVERDUE_REMINDER 逾期催复，COMPLETION_REPORT 自动完成报告，MANUAL_REPORT 手动发送报告，UNKNOWN 类型未识别';

UPDATE digital_qa_ppt_mail_record
SET notification_type = CASE
    WHEN sent_by = 'SYSTEM_REPORT' THEN 'COMPLETION_REPORT'
    WHEN length(trim(reminder_finding_ids)) > 0
        OR subject LIKE '【催复，存在%项待分析反馈】%'
        OR subject LIKE '【反馈逾期提醒】%' THEN 'OVERDUE_REMINDER'
    WHEN sent_by = 'SYSTEM'
        AND (subject LIKE '【分析经办人调整】%' OR body LIKE '<p>你有新增的待办事项，请<a href=%') THEN 'ASSIGNMENT_CHANGE'
    WHEN sent_by = 'SYSTEM'
        AND (subject LIKE '%稿分析事项的通知' OR subject LIKE '%稿待分析事项的通知'
            OR subject LIKE '%-例会材料反馈通知') THEN 'FEEDBACK_REQUEST'
    WHEN length(trim(sent_by)) > 0 AND sent_by <> 'SYSTEM'
        AND (subject LIKE '【材料分析】%' OR subject LIKE '【材料分析，存在%项待分析反馈】%'
            OR subject LIKE '%-例会材料反馈结果通知' OR subject LIKE '%-例会材料反馈通知') THEN 'MANUAL_REPORT'
    ELSE 'UNKNOWN'
END
WHERE notification_type IS NULL;

ALTER TABLE digital_qa_ppt_mail_record ALTER COLUMN notification_type SET DEFAULT 'UNKNOWN';
ALTER TABLE digital_qa_ppt_mail_record ALTER COLUMN notification_type SET NOT NULL;

-- ===== V20261130.3__split_ppt_analysis_notification_types.sql =====
UPDATE digital_qa_ppt_mail_record AS m
SET notification_type = CASE
    WHEN EXISTS (
        SELECT 1 FROM digital_qa_ppt_material_version v WHERE v.id = m.version_id AND v.version_no = 1
    ) THEN 'INITIAL_ANALYSIS'
    WHEN EXISTS (
        SELECT 1 FROM digital_qa_ppt_material_version v WHERE v.id = m.version_id AND v.version_no > 1
    ) THEN 'REANALYSIS'
    ELSE 'UNKNOWN'
END
WHERE m.notification_type = 'FEEDBACK_REQUEST';

COMMENT ON COLUMN digital_qa_ppt_mail_record.notification_type IS
    '通知类型：INITIAL_ANALYSIS 首次分析通知，REANALYSIS 重新分析通知，ASSIGNMENT_CHANGE 经办人调整，OVERDUE_REMINDER 逾期催复，COMPLETION_REPORT 自动完成报告，MANUAL_REPORT 手动发送报告，UNKNOWN 类型未识别';
