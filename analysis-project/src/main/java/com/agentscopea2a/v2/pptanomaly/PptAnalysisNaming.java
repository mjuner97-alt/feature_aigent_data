package com.agentscopea2a.v2.pptanomaly;

/** 材料分析稿共用的材料名称、稿件类型和版本号。 */
final class PptAnalysisNaming {
    private PptAnalysisNaming() {}

    /** 组合原稿名称、稿件阶段和版本号，供通知主题及附件复用。 */
    static String label(String fileName, String versionName, int versionNo) {
        String stage = "初稿".equals(versionName) || "终稿".equals(versionName)
                ? versionName : versionNo == 1 ? "初稿" : "终稿";
        String title = fileName.replaceFirst("(?i)\\.pptx$", "").replaceFirst("[-－](初稿|终稿)$", "");
        return stage + "《" + title + "》V" + versionNo;
    }

    /** 在分析稿名称后追加部门，并替换文件系统保留字符。 */
    static String wordFileName(PptResultService.Report report, String department) {
        String name = label(report.fileName(), report.versionName(), report.versionNo()) + "分析稿" + department;
        return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_") + ".docx";
    }
}
