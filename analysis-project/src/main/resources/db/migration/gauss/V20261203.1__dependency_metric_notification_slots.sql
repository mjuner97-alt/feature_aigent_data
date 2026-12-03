ALTER TABLE dependency_metric_alert_delivery ADD COLUMN IF NOT EXISTS delivery_slot VARCHAR(16);

-- 失败的投递保留历史记录，并释放该时段以便重试。
CREATE UNIQUE INDEX IF NOT EXISTS uk_dependency_metric_alert_delivery_slot
    ON dependency_metric_alert_delivery (alert_date, delivery_slot)
    WHERE delivery_slot IS NOT NULL AND status IN ('PENDING', 'SUCCESS');

COMMENT ON TABLE dependency_metric_alert_delivery IS '依赖指标就绪通知和未就绪预警的邮件投递记录';
COMMENT ON COLUMN dependency_metric_alert_delivery.alert_date IS '通知对应的数据日期';
COMMENT ON COLUMN dependency_metric_alert_delivery.delivery_slot IS '发信时段，READY 表示当日全部就绪通知，WARNING-小时表示该小时的未就绪预警，历史记录为空';
