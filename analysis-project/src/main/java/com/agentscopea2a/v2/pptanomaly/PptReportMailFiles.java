package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.skillManager.notification.NotificationSender.MailFile;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 为材料通知准备完整 PPT 原件和部门 Word 分析稿，缺少任一附件时中止发送。 */
@Component
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptReportMailFiles {
    private final PptAnomalyService materials;
    private final PptResultService results;
    private final PptResultWordWriter writer;

    /** 注入原件读取服务、可见事项汇总服务和 Word 生成器。 */
    public PptReportMailFiles(PptAnomalyService materials, PptResultService results, PptResultWordWriter writer) {
        this.materials = materials;
        this.results = results;
        this.writer = writer;
    }

    /** 按部门可见事项生成双附件，手动发送还需校验操作人的原件下载权限。 */
    List<MailFile> prepare(long versionId, String department, Set<Long> departmentFindings, String operator) {
        if (operator != null && !materials.canDownloadOriginal(versionId, operator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有发送此 PPT 原件的权限");
        }
        var original = materials.originalFile(versionId);
        // 仅自动通知允许零事项，不能用空范围查询整版反馈或绕过手动发送的可见性校验。
        var report = operator == null && departmentFindings.isEmpty()
                ? results.emptyDepartmentReport(versionId)
                : results.generateVisible(versionId, departmentFindings, operator, operator == null);
        var word = new ByteArrayResource(writer.write(report, operator));
        return List.of(new MailFile(original.name(), original.resource()),
                new MailFile(PptAnalysisNaming.wordFileName(report, department), word));
    }
}
