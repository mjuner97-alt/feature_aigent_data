package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.skillManager.notification.NotificationSender.MailFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 准备反馈结果邮件的 Word 汇总和可用的 PPT 原件。 */
@Component
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptReportMailFiles {
    private final PptAnomalyService materials;
    private final PptResultService results;
    private final PptResultWordWriter writer;

    public PptReportMailFiles(PptAnomalyService materials, PptResultService results, PptResultWordWriter writer) {
        this.materials = materials;
        this.results = results;
        this.writer = writer;
    }

    /** 本次发送的附件列表及 PPT 原稿是否可用。 */
    record PreparedReport(List<MailFile> files, boolean originalAttached) {}

    /** 读取该版本的 PPT 原件作为唯一附件，原件缺失时由后台重试。 */
    MailFile requireOriginal(long versionId) {
        var file = materials.originalFile(versionId);
        return new MailFile(file.name(), file.resource());
    }

    /** 按部门可见事项生成 Word，并在原稿可访问时附上 PPT。 */
    PreparedReport prepare(long versionId, String department, Set<Long> departmentFindings, String operator) {
        if (operator != null && !materials.canDownloadOriginal(versionId, operator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有发送此 PPT 原件的权限");
        }
        var original = materials.originalFileIfPresent(versionId);
        // 自动完成通知的事项已按队列中的责任部门限定范围。
        var report = results.generateVisible(versionId, departmentFindings, operator, operator == null);
        var word = new ByteArrayResource(writer.write(report, operator, original.isPresent()));
        var files = new ArrayList<MailFile>(2);
        original.ifPresent(file -> files.add(new MailFile(file.name(), file.resource())));
        files.add(new MailFile(PptAnalysisNaming.wordFileName(report, department), word));
        return new PreparedReport(List.copyOf(files), original.isPresent());
    }
}
