package com.agentscopea2a.v2.hooks;

/**
 * Parses only the textual protocol between {@code ScriptExecTool} and hooks.
 *
 * <p>This class does not persist results, build an SSE response, or render HTML.
 * It only removes the human-readable stdout/stderr envelope and identifies
 * renderable Markdown fenced blocks. The caller decides whether those blocks
 * are cached, replaced with references, or otherwise consumed.
 */
public final class ScriptExecOutputExtractor {

    private static final java.util.regex.Pattern EXIT_HEADER = java.util.regex.Pattern.compile(
            "(?m)^\\[script_exec\\]\\h+scriptId=\\S+\\h+exit=(-?\\d+)\\b");
    private static final java.util.regex.Pattern LAUNCH_FAILURE = java.util.regex.Pattern.compile(
            "script_exec (?:拒绝执行|启动失败)[:：]");

    /**
     * 识别执行器在进程启动前返回的拒绝或启动失败提示。
     * @param output 没有进程退出码的原始返回文本
     * @return 仅当文本以执行器的错误前缀开头时返回 true
     */
    public static boolean isLaunchFailure(String output) {
        // 无执行头的模拟报告也可能引用完整报错，不能在正文中搜索错误关键词。
        return LAUNCH_FAILURE.matcher(output).lookingAt();
    }

    /**
     * 读取执行器写入的退出码，超时或中断时头部前可能有提示行。
     * @param output 脚本执行器返回的完整文本
     * @return 进程退出码，未返回执行头时为 null
     */
    public static Integer exitCode(String output) {
        // 正文可能包含其他脚本的执行记录，只在 stdout 之前识别协议头。
        int end = output.indexOf(STDOUT_MARKER);
        var header = EXIT_HEADER.matcher(output).region(0, end < 0 ? output.length() : end);
        return header.find() ? Integer.valueOf(header.group(1)) : null;
    }

    /** Markers emitted by ScriptExecTool.formatResult(). */
    private static final String STDOUT_MARKER = "─── stdout ";
    private static final String STDERR_MARKER = "─── stderr ";

    /**
     * Matches complete renderable blocks produced by Python scripts.
     * The HTML itself is intentionally kept opaque here; DOM parsing and
     * sanitization happen in the frontend Markdown renderer.
     */
    static final java.util.regex.Pattern RENDERABLE_BLOCK_PATTERN = java.util.regex.Pattern.compile(
            "(?:```\\s*(echarts?|html?|htm)\\s*\\n[\\s\\S]*?```"
                    + "|<(echarts?|echart|html|htm)\\b[^>]*>[\\s\\S]*?</\\2\\s*>"
                    + "|<!doctype\\s+html\\b[^>]*>[\\s\\S]*?</html\\s*>)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Standard GFM table: header, delimiter, and at least one data row. */
    static final java.util.regex.Pattern MARKDOWN_TABLE_PATTERN = java.util.regex.Pattern.compile(
            "^[ \\t]*\\|?[^\\r\\n|]*\\|[^\\r\\n]*\\|?[ \\t]*\\r?\\n"
                    + "^[ \\t]*\\|?[ \\t]*:?-{3,}:?[ \\t]*(?:\\|[ \\t]*:?-{3,}:?[ \\t]*)+\\|?[ \\t]*"
                    + "(?:\\r?\\n^[ \\t]*\\|?[^\\r\\n|]*\\|[^\\r\\n]*\\|?[ \\t]*)+",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.MULTILINE);

    /**
     * Matches the successful in-place download block produced by
     * {@code ScriptExecTool.extractDownloads()}: a complete HTML document
     * (multi-line) whose body carries the download anchor. The failure line
     * ("📥 下载生成失败: ...") is intentionally not matched — it must stay
     * visible to the model instead of being taken over.
     */
    static final java.util.regex.Pattern DOWNLOAD_LINK_PATTERN = java.util.regex.Pattern.compile(
            "(?im)^📥\\s*<!doctype\\s+html\\s*>[\\s\\S]*?<a\\s+href=\"[^\"\\n]*/redirect/download\\?shortCode=[^\"\\n]+\"[^>]*>[^<\\n]+</a>[\\s\\S]*?</html>\\s*$");

    private ScriptExecOutputExtractor() {
    }

    public static String extractStdout(String toolOutput) {
        if (toolOutput == null || toolOutput.isBlank()) {
            return "";
        }

        // Some tools may return plain text without the ScriptExec envelope.
        // In that case preserve the text instead of treating it as empty.
        int stdoutMarker = toolOutput.indexOf(STDOUT_MARKER);
        if (stdoutMarker < 0) {
            return toolOutput.trim();
        }

        int stdoutStart = toolOutput.indexOf('\n', stdoutMarker);
        if (stdoutStart < 0) {
            return "";
        }
        stdoutStart++;

        // Only the stdout section is eligible for HTML/ECharts extraction;
        // stderr may contain diagnostics that must never be rendered.
        int stderrMarker = toolOutput.indexOf("\n" + STDERR_MARKER, stdoutStart);
        String stdout = (stderrMarker >= 0
                ? toolOutput.substring(stdoutStart, stderrMarker)
                : toolOutput.substring(stdoutStart)).trim();
        return "(空)".equals(stdout) ? "" : stdout;
    }

    /** Whether the already-extracted stdout carries at least one download link line. */
    static boolean stdoutHasDownloadLink(String stdout) {
        if (stdout == null || stdout.isBlank()) return false;
        return DOWNLOAD_LINK_PATTERN.matcher(stdout).find();
    }

    /**
     * Returns renderable blocks as text for the caller to process.
     * This method does not send or persist the returned value.
     */
    static String extractRenderableBlocks(String toolOutput) {
        String stdout = extractStdout(toolOutput);
        if (stdout.isBlank()) return "";
        java.util.regex.Matcher matcher = RENDERABLE_BLOCK_PATTERN.matcher(stdout);
        java.util.regex.Matcher tableMatcher = MARKDOWN_TABLE_PATTERN.matcher(stdout);
        java.util.List<java.util.regex.MatchResult> matches = new java.util.ArrayList<>();
        while (matcher.find()) matches.add(matcher.toMatchResult());
        while (tableMatcher.find()) matches.add(tableMatcher.toMatchResult());
        matches.sort(java.util.Comparator.comparingInt(java.util.regex.MatchResult::start));
        StringBuilder result = new StringBuilder();
        for (java.util.regex.MatchResult match : matches) {
            if (result.length() > 0) result.append("\n\n");
            result.append(match.group().trim());
        }
        return result.toString();
    }
}
