package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.skillManager.notification.NotificationSender.MailFile;
import java.io.IOException;
import java.util.Base64;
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

    /** 分派通知使用详情页的 PNG 预览，优先取配套 PDF，缺少 PDF 时渲染 PPT。 */
    String inlineSlide(long versionId, int pageNo) {
        // 收件人已在发送事务内核验，直接内嵌图片字节，避免邮件客户端请求受登录保护的地址。
        var image = materials.renderSlidePreview(versionId, pageNo);
        try (var input = image.getInputStream()) {
            byte[] png = input.readAllBytes();
            if (png.length == 0) throw new IOException("材料原页图片为空");
            return "<p><strong>材料原页：</strong></p>"
                    + "<img alt=\"材料原页\" width=\"900\" style=\"display:block;max-width:100%;height:auto\""
                    + " src=\"data:image/png;base64," + Base64.getEncoder().encodeToString(png) + "\">";
        } catch (IOException e) {
            throw new IllegalStateException("无法读取通知所需的材料原页", e);
        }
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
