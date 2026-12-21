package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.config.datasource.GaussConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** 发布导入确认时已保存的版本快照，不再解析 PPT 或读取全局匹配配置。 */
@Service
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptRuleEngine {
    private final PptAnomalyMapper persistence;
    private final PptFeedbackNotifier notifier;
    private final PptAnomalyService service;

    public PptRuleEngine(PptAnomalyMapper persistence, PptFeedbackNotifier notifier, PptAnomalyService service) {
        this.persistence = persistence;
        this.notifier = notifier;
        this.service = service;
    }

    /** 发布导入快照，继承人工事项、分派及反馈，再按最终名单发送通知。 */
    @Transactional(GaussConfig.TX_NAME)
    public int analyze(long versionId) {
        // 与重识别采用相同的加锁顺序，串行处理同一批次的发布与重识别。
        Long batchId = persistence.versionBatchId(versionId);
        if (batchId == null || persistence.lockBatch(batchId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        }
        String status = persistence.lockVersion(versionId);
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        if ("ANALYZED".equals(status)) {
            notifier.notifyVersionAfterCommit(versionId);
            return persistence.findingCount(versionId);
        }
        if (!"IMPORT_CONFIRMED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先确认导入页面及经办人");
        }
        Long previous = persistence.previous(versionId);
        if (previous != null) persistence.reconcile(versionId, previous);
        // 锁住继承来源，保证读取反馈内容和经办顺序期间不会发生跨事务变更。
        Long source = persistence.previousAnalyzed(versionId);
        if (source != null && "ANALYZED".equals(persistence.lockVersion(source))) {
            service.inheritPreviousVersion(versionId, source);
        }
        persistence.markAnalyzed(versionId);
        // 队列记录随识别快照一起提交，后台线程在提交成功后处理。
        notifier.enqueueSupervisorReports(versionId);
        notifier.enqueueNoFeedbackNotices(versionId);
        notifier.notifyVersionAfterCommit(versionId);
        return persistence.findingCount(versionId);
    }
}
