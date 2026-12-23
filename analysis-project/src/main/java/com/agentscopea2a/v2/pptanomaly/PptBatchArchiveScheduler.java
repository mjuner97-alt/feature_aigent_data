package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

/** 按最新稿上传时间扫描到期批次，每个批次单独提交，避免长时间占用版本锁。 */
@Component
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptBatchArchiveScheduler {
    private static final Logger log = LoggerFactory.getLogger(PptBatchArchiveScheduler.class);
    private final PptAnomalyMapper persistence;
    private final PptAnomalyService service;

    /** 注入到期批次查询接口和负责事务归档的材料服务。 */
    PptBatchArchiveScheduler(PptAnomalyMapper persistence, PptAnomalyService service) {
        this.persistence = persistence;
        this.service = service;
    }

    /** 每轮最多归档 100 个到期批次，结束后间隔 1 小时再扫描，失败批次留到下一轮重试。 */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    public void archiveDueBatches() {
        var now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        for (long id : persistence.dueArchiveBatches(now)) {
            try {
                service.archiveBatchIfDue(id, now);
            } catch (RuntimeException e) {
                log.warn("材料批次 {} 自动归档失败", id, e);
            }
        }
    }
}
