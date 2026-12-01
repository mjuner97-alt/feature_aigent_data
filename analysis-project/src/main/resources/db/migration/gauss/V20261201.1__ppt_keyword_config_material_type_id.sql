DO $$
BEGIN
    ALTER TABLE digital_qa_ppt_keyword_config
        ADD COLUMN material_type_id BIGINT DEFAULT 0;
EXCEPTION WHEN duplicate_column THEN NULL;
END;
$$;

ALTER TABLE digital_qa_ppt_keyword_config
    ALTER COLUMN material_type_id SET DEFAULT 0,
    ALTER COLUMN material_type_id DROP NOT NULL;

UPDATE digital_qa_ppt_keyword_config
SET material_type_id = NULL
WHERE kind = 'department' AND material_type_id = 0;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'digital_qa_ppt_keyword_config'::regclass
          AND conname = 'uk_ppt_config_type_name'
    ) THEN
        ALTER TABLE digital_qa_ppt_keyword_config
            ADD CONSTRAINT uk_ppt_config_type_name UNIQUE (kind, name, material_type_id);
    END IF;
END;
$$;

ALTER TABLE digital_qa_ppt_keyword_config
    DROP CONSTRAINT IF EXISTS digital_qa_ppt_keyword_config_kind_name_key;

CREATE INDEX IF NOT EXISTS idx_ppt_department_keyword_name
    ON digital_qa_ppt_keyword_config (name)
    WHERE kind = 'department';

COMMENT ON COLUMN digital_qa_ppt_keyword_config.material_type_id IS '板块和标题的材料类型配置 ID，0 表示共享或历史配置，部门关键词使用关联表并将此列置空';

DO $$
BEGIN
    BEGIN
        ALTER TABLE digital_qa_ppt_scan_rule
            ADD COLUMN material_type_id BIGINT DEFAULT 0 NOT NULL;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;

    ALTER TABLE digital_qa_ppt_scan_rule
        DROP CONSTRAINT IF EXISTS digital_qa_ppt_scan_rule_pkey;
    ALTER TABLE digital_qa_ppt_scan_rule
        ADD CONSTRAINT digital_qa_ppt_scan_rule_pkey PRIMARY KEY (title, name, material_type_id);

    BEGIN
        ALTER TABLE digital_qa_ppt_title_handler
            ADD COLUMN material_type_id BIGINT DEFAULT 0 NOT NULL;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;

    ALTER TABLE digital_qa_ppt_title_handler
        DROP CONSTRAINT IF EXISTS digital_qa_ppt_title_handler_pkey;
    ALTER TABLE digital_qa_ppt_title_handler
        ADD CONSTRAINT digital_qa_ppt_title_handler_pkey PRIMARY KEY (title, department, user_id, material_type_id);

    BEGIN
        ALTER TABLE digital_qa_ppt_title_detail_link
            ADD COLUMN material_type_id BIGINT DEFAULT 0 NOT NULL;
    EXCEPTION WHEN duplicate_column THEN NULL;
    END;

    ALTER TABLE digital_qa_ppt_title_detail_link
        DROP CONSTRAINT IF EXISTS digital_qa_ppt_title_detail_link_pkey;
    ALTER TABLE digital_qa_ppt_title_detail_link
        ADD CONSTRAINT digital_qa_ppt_title_detail_link_pkey PRIMARY KEY (title, detail_no, link_no, material_type_id);

    COMMENT ON COLUMN digital_qa_ppt_scan_rule.material_type_id IS '材料类型配置 ID，0 表示未归属类型的历史配置';
    COMMENT ON COLUMN digital_qa_ppt_title_handler.material_type_id IS '材料类型配置 ID，0 表示未归属类型的历史配置';
    COMMENT ON COLUMN digital_qa_ppt_title_detail_link.material_type_id IS '材料类型配置 ID，0 表示未归属类型的历史配置';
END;
$$;
