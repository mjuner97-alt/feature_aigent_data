package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.skillManager.notification.NotificationSender.MailFile;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Builds the original PPT and the department feedback export for a report email. */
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

    List<MailFile> prepare(long versionId, Set<Long> departmentFindings, String operator) {
        if (operator != null && !materials.canDownloadOriginal(versionId, operator)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有发送此 PPT 原件的权限");
        }
        var original = materials.originalFile(versionId);
        // Automatic completion mail is already scoped to the queued department's findings.
        var report = results.generateVisible(versionId, departmentFindings, operator, operator == null);
        var word = new ByteArrayResource(writer.write(report, operator));
        return List.of(new MailFile(original.name(), original.resource()),
                new MailFile(PptResultController.wordFileName(report), word));
    }
}
