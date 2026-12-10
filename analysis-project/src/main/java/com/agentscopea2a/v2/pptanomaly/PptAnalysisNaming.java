package com.agentscopea2a.v2.pptanomaly;

/** 材料分析稿共用的材料名称、稿件类型和版本号。 */
final class PptAnalysisNaming {
    private PptAnalysisNaming() {}

    /** 组合原稿名称、稿件阶段和版本号，供通知主题使用。 */
    static String label(String fileName, String versionName, int versionNo) {
        return stage(versionName, versionNo) + titleWithVersion(fileName, versionNo);
    }

    /** 为导出和邮件附件生成分析稿文件名，并替换文件系统保留字符。 */
    static String wordFileName(PptResultService.Report report, String department) {
        String name = "（" + stage(report.versionName(), report.versionNo()) + "）"
                + titleWithVersion(report.fileName(), report.versionNo()) + "分析稿-" + department;
        return name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_") + ".docx";
    }

    /** 优先使用上传时选择的稿件阶段，旧版本按版本号推定。 */
    static String stage(String versionName, int versionNo) {
        return "初稿".equals(versionName) || "终稿".equals(versionName)
                ? versionName : versionNo == 1 ? "初稿" : "终稿";
    }

    /** 移除原稿扩展名和重复的稿件阶段后缀，保留材料名称及版本号。 */
    private static String titleWithVersion(String fileName, int versionNo) {
        return "《" + materialName(fileName) + "》V" + versionNo;
    }

    /** 提取邮件和附件中显示的材料名。 */
    static String materialName(String fileName) {
        return fileName.replaceFirst("(?i)\\.pptx$", "").replaceFirst("[-－](初稿|终稿)$", "");
    }
}
