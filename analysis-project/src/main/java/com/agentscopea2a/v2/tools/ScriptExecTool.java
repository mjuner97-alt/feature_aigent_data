/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.tools;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.config.V2SandboxConfig.SandboxPropertiesV2;
import com.agentscopea2a.v2.sandbox.DockerCliRunner;
import com.agentscopea2a.v2.service.DownloadContentService;
import com.agentscopea2a.v2.skillManager.service.FlowExecutionService;
import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 执行预注册的 Python 指标计算脚本 (script_registry 表内注册).
 *
 * <p>与 {@link SqlRegistryExecTool} 同构 (scriptId + params), 但执行的不是 SQL 而是 Python 脚本.
 * 脚本内部完成 SQL 取数 + pandas 算指标, 一次调用拿到全部数字, 替代 sql_registry_exec +
 * python_exec 两步走.
 *
 * <p><b>执行链路:</b>
 * <pre>
 *   JVM (Spring Boot, plan-b 容器内)
 *     ├── 查 script_registry 取 script_path + params_schema + datasources
 *     ├── 校验 params (白名单) + script_path (正则 + 文件存在)
 *     ├── 解析 datasources JSON 数组, 对每个数据源反查 HikariDataSource 拿 jdbcUrl,
 *     │   转 sqlalchemy URL, 注入环境变量 (GAUSS_DB_URL / MYSQL_DB_URL / CLICKHOUSE_DB_URL)
 *     └── subprocess.run(["python3", scriptAbsPath])
 *           ├── stdin 写入 JSON params
 *           ├── python 脚本读环境变量连 DB, pandas.read_sql + 算指标
 *           └── stdout 输出由注册脚本定义的完整结果
 * </pre>
 *
 * <p><b>为什么同容器 fork 而非 ssh+docker exec:</b>
 * plan-b 镜像已含 python3 + pandas + sqlalchemy + psycopg2 + pymysql + clickhouse-sqlalchemy
 * (Dockerfile:48-53). JVM 与 python3 同容器, 直接 {@code subprocess.run} fork 几十毫秒,
 * 而 {@link PythonExecTool} 走 ssh+docker exec 要 1.5-3s. 详见
 * {@code docs/prompt/python-exec-optimization-plan.md} §四.
 *
 * <p><b>多数据源支持:</b> {@code datasources} 是 JSON 数组 (如 {@code ["gauss","mysql"]}),
 * 支持跨库 join. Java 端按数组注入对应 DB URL 环境变量, 未声明的库不注入 (最小权限).
 *
 * <p><b>安全设计:</b>
 * <ul>
 *   <li>脚本白名单: script_id 必须在 script_registry 表内注册, LLM 不能传任意路径</li>
 *   <li>参数白名单: 参数名必须在 params_schema 内, 多余参数拒执行 (防注入)</li>
 *   <li>路径限制: script_path 正则 {@code ^[a-zA-Z0-9_/.]+\.py$}, 禁 {@code ..}, 必须在
 *       {@code <workspace>/scripts/} 下</li>
 *   <li>DB 账号只读: 由 application-*.properties 配置的账号权限决定, 脚本内 DDL 也执行不了</li>
 *   <li>超时硬上限 300s: 防死循环占满容器资源</li>
 *   <li>stdout/stderr 完整返回；注册脚本必须自行控制输出规模</li>
 * </ul>
 *
 * <p><b>Bean wiring:</b> 由 {@link com.agentscopea2a.v2.config.V2ToolConfig} 创建 bean,
 * 注入 mysqlDataSource + gaussDataSource + clickHouseDataSource + ScriptRegistryMapper + workspacePath.
 */
public class ScriptExecTool {

    private static final Logger log = LoggerFactory.getLogger(ScriptExecTool.class);

    /** script_path 合法格式: 仅字母数字下划线斜线连字符, 必须以 .py 结尾, 禁 .. 逃逸. */
    private static final Pattern SCRIPT_PATH_PATTERN =
            Pattern.compile("^[a-zA-Z0-9_/-]+\\.py$");

    /** 解析 datasources JSON 数组用的 ObjectMapper. */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 超时硬上限, 防 LLM 通过 entry.timeoutSeconds 传 99999. */
    private static final int MAX_TIMEOUT_SECONDS = 300;

    // ── stdout 下载块协议 (方案 A: 脚本声明下载内容, Java 剥离后落库生成短链) ──
    // 标记必须行首出现, 防业务数据偶然出现同名字符串误触发. 见 docs/script-exec-sql-dispatch-and-download-plan.md §4.1
    static final String DOWNLOAD_META_MARKER = "<<<DOWNLOAD_META>>>";
    static final String DOWNLOAD_CONTENT_MARKER = "<<<DOWNLOAD_CONTENT>>>";
    static final String DOWNLOAD_END_MARKER = "<<<DOWNLOAD_END>>>";
    private static final Pattern DOWNLOAD_META_JSON =
            Pattern.compile("^" + Pattern.quote(DOWNLOAD_META_MARKER) + "\\s*(\\{.*})\\s*$");
    /** Built-in rendering smoke test that does not require a Python runtime or a script file. */
    static final String WEEKLY_BUSINESS_MOCK_ID = "weekly_business_html_brief_mock";
    /** 空 HTML 布局回归演示：命中后只返回空 HTML，不读文件、不启动 Python。 */
    static final String EMPTY_HTML_MOCK_ID = "empty_html_flow_demo";
    /** 动态时间参数测试：版本数组、年份单值；直接返回模拟数据，不启动 Python。 */
    static final String DYNAMIC_PARAMS_MOCK_ID = "dynamic_params_version_year_mock";

    /**
     * 演示用模拟脚本 id:命中后不查磁盘、不启动 python,直接返回模拟 HTML 报告。
     * 用于本机没有 python 执行环境时跑通试跑与长任务流程链路。
     */
    private static final Set<String> MOCK_SCRIPT_IDS = Set.of(
            "sales_daily_report", "user_retention_analysis", "inventory_turnover",
            "channel_conversion_funnel", "monthly_revenue_forecast", "region_sales_rank");

    /**
     * opengauss-jdbc jar 路径 (容器内 .m2 缓存, Dockerfile build 时预填).
     * psycopg2 不支持 openGauss SHA256 SASL 认证, Python 脚本需用 JPype 调此 jar.
     * 详见 docs/table-mertics/test_opengauss_connection.py
     */
    private static final String OPENGAUSS_JAR_PATH =
            "/root/.m2/repository/org/opengauss/opengauss-jdbc/5.1.0/opengauss-jdbc-5.1.0.jar";

    private final Map<String, DataSource> dataSourceMap;
    private final ScriptRegistryMapper registryMapper;
    private final String workspacePath;
    private final SandboxPropertiesV2.Sandbox sandbox;
    private final String containerWorkspacePath;
    private final DownloadContentService downloadContentService;
    private final FlowExecutionService flowExecutionService;
    /** Bound by the backend for one execution; never supplied by the model or mutated on the shared bean. */
    private final String triggerUserId;
    private final String executionSessionId;

    static final String REPORT_TEMPLATE_PREFIX = "report_template:";
    /**
     * 启动时从数据源配置算好的默认 env: Gauss 凭据对所有 script_exec 子进程默认可用
     * (_sql_registry 读 sql_registry 表要过 GaussDB, 不要求脚本 datasources 声明 gauss).
     * gaussDs 未注入/配置异常时为空 map, 脚本内 Gauss 访问报 env 未设置.
     */
    private final Map<String, String> defaultEnv;

    public ScriptExecTool(DataSource mysqlDs,
                          DataSource gaussDs,
                          DataSource clickHouseDs,
                          ScriptRegistryMapper registryMapper,
                          String workspacePath,
                          SandboxPropertiesV2 sandboxProps,
                          String containerWorkspacePath,
                          DownloadContentService downloadContentService) {
        this(mysqlDs, gaussDs, clickHouseDs, registryMapper, workspacePath, sandboxProps,
                containerWorkspacePath, downloadContentService, null);
    }

    public ScriptExecTool(DataSource mysqlDs,
                          DataSource gaussDs,
                          DataSource clickHouseDs,
                          ScriptRegistryMapper registryMapper,
                          String workspacePath,
                          SandboxPropertiesV2 sandboxProps,
                          String containerWorkspacePath,
                          DownloadContentService downloadContentService,
                          FlowExecutionService flowExecutionService) {
        Map<String, DataSource> m = new LinkedHashMap<>();
        m.put("mysql", mysqlDs);
        m.put("gauss", gaussDs);
        m.put("clickhouse", clickHouseDs);
        this.dataSourceMap = Collections.unmodifiableMap(m);
        this.registryMapper = registryMapper;
        this.workspacePath = workspacePath;
        this.sandbox = sandboxProps != null ? sandboxProps.getSandbox() : null;
        this.containerWorkspacePath = containerWorkspacePath == null || containerWorkspacePath.isBlank()
                ? "/workspace" : containerWorkspacePath;
        this.downloadContentService = downloadContentService;
        this.flowExecutionService = flowExecutionService;
        this.triggerUserId = null;
        this.executionSessionId = null;
        Map<String, String> de = new LinkedHashMap<>();
        try {
            injectGaussJdbcEnv(de, gaussDs);
        } catch (Exception e) {
            log.warn("script_exec 启动时计算默认 Gauss env 失败 (脚本内 Gauss 访问将报 env 未设置): {}", e.getMessage());
        }
        this.defaultEnv = Collections.unmodifiableMap(de);
    }

    private ScriptExecTool(ScriptExecTool source, String userId, String sessionId) {
        this.dataSourceMap = source.dataSourceMap;
        this.defaultEnv = source.defaultEnv;
        this.registryMapper = source.registryMapper;
        this.workspacePath = source.workspacePath;
        this.sandbox = source.sandbox;
        this.containerWorkspacePath = source.containerWorkspacePath;
        this.downloadContentService = source.downloadContentService;
        this.flowExecutionService = source.flowExecutionService;
        this.triggerUserId = userId;
        this.executionSessionId = sessionId == null || sessionId.isBlank()
                ? "report-template-" + java.util.UUID.randomUUID() : sessionId;
    }

    /** Create an immutable execution-scoped tool without changing script_exec business parameters. */
    public ScriptExecTool forExecution(String userId, String sessionId) {
        return new ScriptExecTool(this, userId, sessionId);
    }

    static boolean isReportTemplateScriptId(String scriptId) {
        return scriptId != null && scriptId.startsWith(REPORT_TEMPLATE_PREFIX)
                && !scriptId.substring(REPORT_TEMPLATE_PREFIX.length()).trim().isEmpty();
    }

    @Tool(
            name = "script_exec",
            description = "执行预注册指标脚本。scriptId 可来自当前 Skill 固定流程或 tool_index；参数以 Skill 或 toolMetaInfo 为准。"
                    + "提交报告流程时使用 report_template:<模板名称>，params 留空。"
                    + "脚本可自带明细下载块（文件名固化在脚本内），调用方无需传下载参数。")
    public ToolResultBlock scriptExec(
            @ToolParam(
                    name = "scriptId",
                    description = "当前 Skill 或 tool_index 提供的脚本工具 ID；报告流程使用 report_template:<模板名称>")
                    String scriptId,
            @ToolParam(
                    name = "params",
                    description = "可选；参数以 toolMetaInfo 为准",
                    required = false)
                    Map<String, Object> params) {
        return executeScript(scriptId, params, false);
    }

    private ToolResultBlock executeScript(String scriptId, Map<String, Object> params, boolean background) {

        if (scriptId == null || scriptId.isBlank()) {
            return ToolResultBlock.text("script_exec 拒绝执行: scriptId 不能为空。若当前 Skill 已指定 scriptId，"
                    + "请按 Skill 正文原样填写；没有固定 ID 时才通过 tool_index 查询");
        }
        if (scriptId.startsWith(REPORT_TEMPLATE_PREFIX)) {
            if (background) return ToolResultBlock.error("script_exec 拒绝执行：后台脚本节点不允许嵌套提交报告模板");
            if (params != null && !params.isEmpty()) {
                return ToolResultBlock.error("报告模板仅接受 scriptId=report_template:<模板名称>，不接受 params");
            }
            return submitReportTemplate(scriptId.substring(REPORT_TEMPLATE_PREFIX.length()).trim());
        }
        if (DYNAMIC_PARAMS_MOCK_ID.equals(scriptId)) {
            return dynamicParamsMock(params);
        }
        if (WEEKLY_BUSINESS_MOCK_ID.equals(scriptId)) {
            return ToolResultBlock.text(formatWeeklyBusinessMock(params));
        }
        if (EMPTY_HTML_MOCK_ID.equals(scriptId)) {
            Object demoVersion = params == null ? null : params.get("demo_version");
            Object demoVersions = params == null ? null : params.get("demo_versions");
            String suffix = demoVersion == null && demoVersions == null
                    ? "intentionally empty html" : "empty html demo: version=" + demoVersion + ", versions=" + demoVersions;
            return ToolResultBlock.text("```html\n<!-- " + suffix + " -->\n```");
        }
        if (MOCK_SCRIPT_IDS.contains(scriptId)) {
            return ToolResultBlock.text(formatMockHtmlReport(scriptId, params));
        }
        if (registryMapper == null) {
            return ToolResultBlock.text("script_exec 不可用: registryMapper 未注入 (检查 ScriptRegistryMapper bean)");
        }

        // 1. 查 script_registry 表
        ScriptRegistryEntry entry;
        try {
            entry = registryMapper.selectByScriptId(scriptId);
        } catch (Exception e) {
            log.error("script_exec 查询 script_registry 失败: scriptId={}", scriptId, e);
            return ToolResultBlock.text("script_exec 查询 script_registry 失败: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        if (entry == null) {
            return ToolResultBlock.text("script_exec 拒绝执行: scriptId='" + scriptId
                    + "' 不存在或不可用。若当前 Skill 已固定 scriptId，请核对 Skill 原文后原样重试（传入的 ID 可能抄错），"
                    + "不要改猜其他 ID，也不要改用 tool_index 重新发现；若确属 ID 失效，请如实向用户报告");
        }

        String scriptPath = entry.getScriptPath();
        if (scriptPath == null || scriptPath.isBlank()) {
            return ToolResultBlock.text("script_exec 拒绝执行: script_id='" + scriptId
                    + "' 的 script_path 为空 (开发人员录入失误?)");
        }
        if (!SCRIPT_PATH_PATTERN.matcher(scriptPath).matches() || scriptPath.contains("..")) {
            return ToolResultBlock.text("script_exec 拒绝执行: script_path '" + scriptPath
                    + "' 不合法 (仅字母数字下划线斜线连字符, 必须 .py 结尾, 禁 .. 逃逸)");
        }

        // 2. 校验 params (白名单 + 必填)
        Set<String> declaredParams = parseParamNames(entry.getParamsSchema());
        Map<String, Object> paramMap = params == null ? Collections.emptyMap() : new LinkedHashMap<>(params);
        for (Map.Entry<String, Object> e : paramMap.entrySet()) {
            if (!declaredParams.contains(e.getKey())) {
                return ToolResultBlock.text("script_exec 拒绝执行: 参数 '" + e.getKey()
                        + "' 不在 script_id=" + scriptId + " 的 params_schema 内. 已声明参数: " + declaredParams
                        + " (多余参数一律拒执行, 防注入)");
            }
        }
        String missingRequired = checkRequiredParams(entry.getParamsSchema(), paramMap);
        if (missingRequired != null) {
            return ToolResultBlock.text("script_exec 拒绝执行: 缺少必填参数: " + missingRequired
                    + " (scriptId=" + scriptId + ")");
        }

        // 3. 解析 datasources JSON 数组
        List<String> dsList;
        try {
            dsList = parseDatasources(entry.getDatasources());
        } catch (IllegalArgumentException e) {
            return ToolResultBlock.text("script_exec 拒绝执行: script_id='" + scriptId
                    + "' datasources 字段解析失败: " + e.getMessage());
        }
        if (dsList.isEmpty()) {
            return ToolResultBlock.text("script_exec 拒绝执行: script_id='" + scriptId
                    + "' datasources 为空数组, 至少需要一个数据源");
        }

        // 4. 拼脚本绝对路径 + 检查文件存在
        //    容器模式 (ssh+docker / local-docker): 存在性检查在容器内做 (docker exec test -f) —
        //    业务人员直接把 .py 上传到服务器共享容器, 开发本地 workspace 往往没有该文件,
        //    宿主机检查会误报 "脚本文件不存在". 容器内路径安全由 SCRIPT_PATH_PATTERN + 禁 .. 兜底.
        //    host-python fallback: 仍检查宿主机文件.
        Path scriptsDir = Paths.get(workspacePath).toAbsolutePath().resolve("scripts");
        Path scriptAbsPath = scriptsDir.resolve(scriptPath).normalize().toAbsolutePath();
        if (!scriptAbsPath.startsWith(scriptsDir)) {
            return ToolResultBlock.text("script_exec 拒绝执行: script_path '" + scriptPath
                    + "' 解析后逃逸出 scripts 目录 (安全限制)");
        }
        // 容器内路径: containerWorkspacePath + /scripts/ + scriptPath (scriptPath 已通过正则校验,
        // 不含 .. 逃逸, 拼接安全)
        String containerScriptPath = containerWorkspacePath + "/scripts/" + scriptPath;
        boolean containerMode = sandbox != null && sandbox.isEnabled() && !isBlank(sandbox.getSharedContainerName());
        if (containerMode) {
            try {
                DockerCliRunner.CommandResult r = DockerCliRunner.run(
                        (int) Math.max(5, sandbox.getRemoteDockerTimeoutSeconds()),
                        "exec", sandbox.getSharedContainerName(), "test", "-f", containerScriptPath);
                if (r.exitCode() != 0) {
                    return ToolResultBlock.text("script_exec 拒绝执行: 容器内脚本不存在: " + containerScriptPath
                            + "\n排查: 业务人员上传的 .py 是否在共享容器 " + sandbox.getSharedContainerName()
                            + " 的 scripts 目录下? (宿主机本地有无该文件不影响执行)");
                }
            } catch (Exception e) {
                log.error("script_exec 容器内脚本存在性检查失败: scriptId={} path={}", scriptId, containerScriptPath, e);
                return ToolResultBlock.text("script_exec 拒绝执行: 容器内脚本存在性检查失败: " + e.getMessage()
                        + "\n排查: 共享容器 " + sandbox.getSharedContainerName() + " 是否在运行? docker 命令链路是否通?");
            }
        } else if (!Files.isRegularFile(scriptAbsPath)) {
            return ToolResultBlock.text("script_exec 拒绝执行: 脚本文件不存在: " + scriptAbsPath
                    + "\n排查: 开发人员是否已把 .py 部署到 workspace/scripts/ 下?"
                    + "\n若刚注册 script_registry 但未部署 .py, 请同步部署后再调.");
        }

        // 5. 注入环境变量
        //    gauss (openGauss): 注入 GAUSS_JDBC_URL/USER/PASS/JAR, Python 用 JPype + opengauss-jdbc
        //      (psycopg2 不支持 openGauss SHA256 SASL 认证)
        //    mysql / clickhouse: 注入 MYSQL_DB_URL / CLICKHOUSE_DB_URL (sqlalchemy URL)
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PYTHONIOENCODING", "utf-8");
        // LC_ALL=C.UTF-8 仅在容器内 (ssh+docker / local-docker) 设; Windows host python 无此 locale
        if (sandbox != null && sandbox.isEnabled() && !isBlank(sandbox.getSharedContainerName())) {
            env.put("LC_ALL", "C.UTF-8");
        }
        // 默认 env (启动时从 gaussDs 配置算好): Gauss 凭据对所有脚本子进程默认可用 ——
        // _sql_registry 读 sql_registry 表要过 GaussDB, 不要求脚本 datasources 声明 gauss.
        // 声明了 gauss 的脚本由下方循环注入同值覆盖.
        env.putAll(defaultEnv);
        for (String ds : dsList) {
            DataSource dataSource = dataSourceMap.get(ds);
            if (dataSource == null) {
                return ToolResultBlock.text("script_exec 拒绝执行: script_id='" + scriptId
                        + "' datasources 含未知数据源 '" + ds + "' (支持: mysql/gauss/clickhouse)");
            }
            if ("gauss".equals(ds)) {
                try {
                    injectGaussJdbcEnv(env, dataSource);
                } catch (Exception e) {
                    log.error("script_exec 注入 GaussDB JDBC 环境变量失败", e);
                    return ToolResultBlock.text("script_exec 拒绝执行: GaussDB JDBC 参数提取失败: "
                            + e.getMessage());
                }
            } else {
                String sqlalchemyUrl;
                try {
                    sqlalchemyUrl = toSqlalchemyUrl(dataSource, ds);
                } catch (Exception e) {
                    log.error("script_exec 转换 sqlalchemy URL 失败: ds={}", ds, e);
                    return ToolResultBlock.text("script_exec 拒绝执行: 数据源 '" + ds
                            + "' URL 转换失败: " + e.getMessage());
                }
                String envKey = ds.toUpperCase() + "_DB_URL";
                env.put(envKey, sqlalchemyUrl);
            }
        }

        // PYTHONPATH: 让子目录脚本 (如 <userId>/q2_1_metrics_by_dept_version.py) 能 import
        // 父目录 scripts/ 下的共享模块 (_gauss_jdbc.py 等). host-python 模式用宿主机路径,
        // ssh+docker / local-docker 模式用容器内路径 (子进程跑在容器内, 看不到宿主机路径).
        String pythonPath = (sandbox != null && sandbox.isEnabled() && !isBlank(sandbox.getSharedContainerName()))
                ? containerWorkspacePath + "/scripts"
                : scriptsDir.toString();
        env.put("PYTHONPATH", pythonPath);

        // 6. 启动子进程
        int timeout = resolveScriptTimeout(entry.getTimeoutSeconds(), background);

        List<String> command = buildCommand(scriptAbsPath.toString(), containerScriptPath, env);

        log.info("script_exec: scriptId={} transport={} hostPath={} containerPath={} datasources={} timeout={}s params={}",
                scriptId, describeTransport(command), scriptAbsPath, containerScriptPath,
                dsList, timeout, paramMap);

        // Long-task reports render tables with their own CSS.
        return runProcess(command, env, paramMap, scriptId, timeout, !background);
    }

    static int resolveScriptTimeout(Integer configured, boolean background) {
        int cap = background
                ? com.agentscopea2a.v2.skillManager.config.SkillFlowProperties.NODE_EXECUTION_TIMEOUT_MINUTES * 60
                : MAX_TIMEOUT_SECONDS;
        return configured == null || configured <= 0 ? 60 : Math.min(configured, cap);
    }

    private ToolResultBlock submitReportTemplate(String templateName) {
        if (flowExecutionService == null) {
            return ToolResultBlock.error("{\"message\":\"报告模板入口不可用\"}");
        }
        String userId = triggerUserId;
        String sessionId = executionSessionId;
        if (userId == null || userId.isBlank() || "anonymous".equals(userId)) {
            return ToolResultBlock.error("报告模板提交失败：执行上下文缺少用户身份");
        }
        if (sessionId == null || sessionId.isBlank()) {
            return ToolResultBlock.error("报告模板提交失败：执行上下文缺少会话标识");
        }
        try {
            var result = flowExecutionService.triggerReportTemplate(templateName, userId, sessionId);
            log.info("Report template accepted: templateName={}, executionId={}, userId={}, sessionId={}, created={}",
                    templateName, result.execution().getId(), userId, sessionId, result.created());
            String name = result.execution().getFlowName();
            if (name == null || name.isBlank()) name = templateName;
            return ToolResultBlock.text(name + (result.created() ? "已提交" : "正在执行")
                    + "，不要等待结果或调用 wait_async_results。执行结果会通过邮件通知您，请直接告知用户已提交并结束本轮。");
        } catch (IllegalStateException e) {
            log.warn("report template submission rejected: templateName={}, userId={}, reason={}", templateName, userId, e.getMessage());
            String reason = e.getMessage() == null ? "unknown" : e.getMessage().replace("\\", "\\\\").replace("\"", "\\\"");
            return ToolResultBlock.error("{\"message\":\"报告模板提交失败\",\"reason\":\"" + reason + "\"}");
        }
    }

    /** Generates deterministic renderable output entirely in Java for local smoke tests. */
    static String formatWeeklyBusinessMock(Map<String, Object> params) {
        int weeks = 4;
        if (params != null && params.get("weeks") != null) {
            try { weeks = Math.max(1, Math.min(8, Integer.parseInt(String.valueOf(params.get("weeks"))))); }
            catch (NumberFormatException ignored) { }
        }
        String line = params == null || params.get("business_line") == null
                ? "全部业务线" : String.valueOf(params.get("business_line"));
        int[] revenue = {128, 142, 151, 168, 176, 184, 193, 207};
        int[] orders = {860, 910, 980, 1060, 1110, 1180, 1230, 1310};
        String[] labels = {"第1周", "第2周", "第3周", "第4周", "第5周", "第6周", "第7周", "第8周"};
        StringBuilder labelJson = new StringBuilder("[");
        StringBuilder revenueJson = new StringBuilder("[");
        StringBuilder orderJson = new StringBuilder("[");
        for (int i = 0; i < weeks; i++) {
            if (i > 0) { labelJson.append(','); revenueJson.append(','); orderJson.append(','); }
            labelJson.append('"').append(labels[i]).append('"'); revenueJson.append(revenue[i]); orderJson.append(orders[i]);
        }
        labelJson.append(']'); revenueJson.append(']'); orderJson.append(']');
        int latest = revenue[weeks - 1], previous = weeks > 1 ? revenue[weeks - 2] : latest;
        double change = previous == 0 ? 0 : Math.round((latest - previous) * 1000.0 / previous) / 10.0;
        return "```html\n"
                + "<div style='font-family:Microsoft YaHei;padding:20px;background:#f5f7fa;'>"
                + "<div style='background:#fff;border-radius:10px;padding:25px;box-shadow:0 2px 8px rgba(0,0,0,0.06);'>"
                + "<h2 style='color:#2c3e50;margin:0 0 5px 0;'>📊 每周经营数据快报</h2>"
                + "<p style='color:#7f8c8d;font-size:13px;margin:0 0 15px 0;'>业务范围：" + line + " ｜ 最近 " + weeks + " 周</p>"
                + "<div style='background:linear-gradient(135deg,#667eea,#764ba2);color:#fff;padding:18px 22px;border-radius:8px;margin:10px 0 20px 0;display:flex;justify-content:space-between;'>"
                + "<div><span style='font-size:13px;opacity:0.9;'>本周收入</span><br><span style='font-size:32px;font-weight:bold;'>" + latest + " 万元</span></div>"
                + "<div style='text-align:right;'><span style='font-size:13px;opacity:0.9;'>较上周</span><br><span style='font-size:20px;font-weight:bold;color:" + (Double.parseDouble(String.valueOf(change)) >= 0 ? "#2ecc71" : "#e74c3c") + ";'>" + (Double.parseDouble(String.valueOf(change)) >= 0 ? "↑" : "↓") + " " + Math.abs(Double.parseDouble(String.valueOf(change))) + "%</span></div>"
                + "</div>"
                + "<p style='color:#95a5a6;font-size:12px;text-align:center;margin-top:20px;padding-top:12px;border-top:1px solid #eee;'>© 2026 经营数据分析 · 内部参考</p>"
                + "</div></div>\n"
                + "```\n\n"
                + "## 趋势图\n"
                + "```echarts\n"
                + "{\"title\":{\"text\":\"周收入与订单趋势\"},\"tooltip\":{\"trigger\":\"axis\"},\"xAxis\":{\"type\":\"category\",\"data\":" + labelJson + "},\"yAxis\":[{\"type\":\"value\"},{\"type\":\"value\"}],\"series\":[{\"name\":\"收入(万元)\",\"type\":\"line\",\"data\":" + revenueJson + "},{\"name\":\"订单数\",\"type\":\"bar\",\"yAxisIndex\":1,\"data\":" + orderJson + "}]}\n"
                + "```\n\n"
                + "## 收入构成\n"
                + "```echarts\n"
                + "{\"title\":{\"text\":\"业务线收入构成\",\"left\":\"center\"},\"tooltip\":{\"trigger\":\"item\"},\"series\":[{\"name\":\"收入占比\",\"type\":\"pie\",\"data\":[{\"name\":\"线上直营\",\"value\":42},{\"name\":\"渠道分销\",\"value\":33},{\"name\":\"企业客户\",\"value\":25}]}]}\n"
                + "```";
    }

    /**
     * 销售日报样例渲染入口，供回归测试和本地手动验证使用。
     *
     * <p>该方法保留独立名称，避免把“周经营快报”的历史桩输出误当成销售日报；
     * 返回完整 HTML 文档，页面外壳不设置 padding、背景色或阴影，交给汇总报告容器统一布局。
     */
    static String formatSalesDailyReportMock(Map<String, Integer> params) {
        int days = params == null || params.get("days") == null
                ? 7 : Math.max(1, Math.min(31, params.get("days")));
        StringBuilder rows = new StringBuilder();
        for (int i = 1; i <= days; i++) {
            rows.append("<tr><td>第").append(i).append("天</td><td>")
                    .append(30 + i * 4).append("</td><td>")
                    .append(180 + i * 23).append("</td><td>")
                    .append(1450 + i * 9).append("</td></tr>");
        }
        return "<!doctype html><html lang='zh-CN'><head><meta charset='UTF-8'>"
                + "<style>body{font-family:Microsoft YaHei,Arial,sans-serif;color:#1f2937}"
                + "table{border-collapse:collapse;width:100%}th,td{padding:8px 12px;text-align:right;"
                + "border:1px solid #e2e8f0}th:first-child,td:first-child{text-align:left}"
                + "th{background:#f8fafc}</style></head><body>"
                + "<h2>销售日报</h2><p>最近 " + days + " 天</p>"
                + "<table><thead><tr><th>日期</th><th>收入(万元)</th><th>订单数</th><th>客单价(元)</th></tr></thead>"
                + "<tbody>" + rows + "</tbody></table></body></html>";
    }

    /**
     * 模拟脚本统一输出:自包含 HTML 报告(内联样式,零外部依赖),
     * 内容含参数回显 + 多组明细表格 + ECharts 折线/柱状/饼图,用于演示与链路验证。
     */
    private static String formatMockHtmlReport(String scriptId, Map<String, Object> params) {
        int weeks = 4;
        if (params != null && params.get("weeks") != null) {
            try { weeks = Math.max(1, Math.min(8, Integer.parseInt(String.valueOf(params.get("weeks"))))); }
            catch (NumberFormatException ignored) { }
        }
        String line = params == null || params.get("business_line") == null
                ? "全部业务线" : String.valueOf(params.get("business_line"));
        int[] revenue = {128, 142, 151, 168, 176, 184, 193, 207};
        int[] orders = {860, 910, 980, 1060, 1110, 1180, 1230, 1310};
        String[] labels = {"第1周", "第2周", "第3周", "第4周", "第5周", "第6周", "第7周", "第8周"};
        StringBuilder labelJson = new StringBuilder("[");
        StringBuilder revenueJson = new StringBuilder("[");
        StringBuilder orderJson = new StringBuilder("[");
        for (int i = 0; i < weeks; i++) {
            if (i > 0) { labelJson.append(','); revenueJson.append(','); orderJson.append(','); }
            labelJson.append('"').append(labels[i]).append('"'); revenueJson.append(revenue[i]); orderJson.append(orders[i]);
        }
        labelJson.append(']'); revenueJson.append(']'); orderJson.append(']');
        int latest = revenue[weeks - 1], previous = weeks > 1 ? revenue[weeks - 2] : latest;
        double change = previous == 0 ? 0 : Math.round((latest - previous) * 1000.0 / previous) / 10.0;

        // 明细表格: 4 大区 × 8 业务线 = 32 行 × 16 列 (确定性伪随机, 每次输出一致)
        String[] regions = {"华东大区", "华北大区", "华南大区", "西部大区"};
        String[] bizLines = {"线上直营", "渠道分销", "企业客户", "会员运营", "跨境业务", "新零售", "直播电商", "线下门店"};
        String[] owners = {"张伟", "李娜", "王强", "赵敏", "刘洋", "陈静", "杨帆", "周婷"};
        String[] headers = {"业务线", "大区", "负责人", "订单数", "收入(万元)", "销售目标(万元)", "完成率", "客单价(元)",
                "转化率", "毛利率", "退款率", "环比增幅", "新客数", "复购率", "库存周转(天)", "状态"};
        String[] headerAlign = {"left", "left", "left", "right", "right", "right", "right", "right",
                "right", "right", "right", "right", "right", "right", "right", "center"};
        StringBuilder detailRows = new StringBuilder();
        int seq = 0;
        for (String region : regions) {
            for (String biz : bizLines) {
                seq++;
                int ord = 600 + (seq * 97 + 31) % 700;                 // 订单数
                int rev = 60 + (seq * 53 + 17) % 180;                  // 收入(万元)
                int target = rev + 20 + (seq * 29) % 60;               // 销售目标(万元)
                double completion = Math.round(rev * 1000.0 / target) / 10.0;             // 完成率 %
                int price = rev * 10000 / Math.max(ord, 1);            // 客单价(元)
                double conv = Math.round((2 + (seq * 37 % 60) / 10.0) * 10) / 10.0;       // 转化率 %
                double gross = Math.round((15 + (seq * 23 % 40) / 10.0) * 10) / 10.0;     // 毛利率 %
                double refund = Math.round((seq * 17 % 50) / 10.0 * 10) / 10.0;           // 退款率 %
                double mom = Math.round(((seq * 71 + 13) % 200 - 90) / 10.0 * 10) / 10.0; // 环比 %
                int newCust = 50 + (seq * 83) % 450;                   // 新客数
                double repurchase = Math.round((20 + (seq * 41 % 55) / 10.0) * 10) / 10.0; // 复购率 %
                int turnover = 15 + (seq * 13) % 35;                   // 库存周转(天)
                boolean up = mom >= 0;
                String status = completion >= 100 ? "优秀" : completion >= 85 ? "正常" : "待改进";
                String statusColor = completion >= 100 ? "#27ae60" : completion >= 85 ? "#f39c12" : "#e74c3c";
                String td = "padding:8px 12px;"
                        + (seq % 2 == 0 ? "background:#f8f9fb;" : "");
                detailRows.append("<tr>")
                        .append("<td style='").append(td).append("text-align:left;white-space:nowrap;'>").append(biz).append("</td>")
                        .append("<td style='").append(td).append("text-align:left;white-space:nowrap;color:#7f8c8d;'>").append(region).append("</td>")
                        .append("<td style='").append(td).append("text-align:left;white-space:nowrap;'>").append(owners[seq % owners.length]).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(ord).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(rev).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(target).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;font-weight:bold;color:")
                        .append(completion >= 100 ? "#2ecc71" : completion >= 85 ? "#f39c12" : "#e74c3c").append(";'>")
                        .append(completion).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(price).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(conv).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(gross).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(refund).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;font-weight:bold;color:").append(up ? "#2ecc71" : "#e74c3c").append(";'>")
                        .append(up ? "↑ " : "↓ ").append(Math.abs(mom)).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(newCust).append("</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(repurchase).append("%</td>")
                        .append("<td style='").append(td).append("text-align:right;'>").append(turnover).append("</td>")
                        .append("<td style='").append(td).append("text-align:center;'>")
                        .append("<span style='display:inline-block;padding:2px 10px;border-radius:10px;font-size:12px;white-space:nowrap;background:").append(statusColor).append("1a;color:").append(statusColor).append(";'>")
                        .append(status).append("</span></td>")
                        .append("</tr>");
            }
        }
        StringBuilder detailHeader = new StringBuilder();
        for (int i = 0; i < headers.length; i++) {
            detailHeader.append("<th style='padding:10px 12px;text-align:").append(headerAlign[i])
                    .append(";white-space:nowrap;font-weight:600;'>").append(headers[i]).append("</th>");
        }
        String detailTable = "<h3 style='color:#2c3e50;font-size:16px;margin:25px 0 12px 0;'>📋 业务线明细数据（共 " + seq + " 行 × " + headers.length + " 列）</h3>"
                + "<div style='overflow-x:auto;'>"
                + "<table style='border-collapse:collapse;width:100%;font-size:13px;color:#34495e;'>"
                + "<thead><tr style='background:linear-gradient(135deg,#667eea,#764ba2);color:#fff;'>" + detailHeader + "</tr></thead>"
                + "<tbody>" + detailRows + "</tbody></table></div>";

        return ""
                + "<div style='font-family:Microsoft YaHei;padding:20px;background:#f5f7fa;'>"
                + "<div style='background:#fff;border-radius:10px;padding:25px;box-shadow:0 2px 8px rgba(0,0,0,0.06);'>"
                + "<h2 style='color:#2c3e50;margin:0 0 5px 0;'>📊 每周经营数据快报</h2>"
                + "<p style='color:#7f8c8d;font-size:13px;margin:0 0 15px 0;'>业务范围：" + line + " ｜ 最近 " + weeks + " 周</p>"
                + "<div style='background:linear-gradient(135deg,#667eea,#764ba2);color:#fff;padding:18px 22px;border-radius:8px;margin:10px 0 20px 0;display:flex;justify-content:space-between;'>"
                + "<div><span style='font-size:13px;opacity:0.9;'>本周收入</span><br><span style='font-size:32px;font-weight:bold;'>" + latest + " 万元</span></div>"
                + "<div style='text-align:right;'><span style='font-size:13px;opacity:0.9;'>较上周</span><br><span style='font-size:20px;font-weight:bold;color:" + (Double.parseDouble(String.valueOf(change)) >= 0 ? "#2ecc71" : "#e74c3c") + ";'>" + (Double.parseDouble(String.valueOf(change)) >= 0 ? "↑" : "↓") + " " + Math.abs(Double.parseDouble(String.valueOf(change))) + "%</span></div>"
                + "</div>"
                + detailTable
                + "<p style='color:#95a5a6;font-size:12px;text-align:center;margin-top:20px;padding-top:12px;'>© 2026 经营数据分析 · 内部参考</p>"
                + "</div></div>\n"
                + "\n\n"
                + "## 趋势图\n"
                + "```echarts\n"
                + "{\"title\":{\"text\":\"周收入与订单趋势\"},\"tooltip\":{\"trigger\":\"axis\"},\"xAxis\":{\"type\":\"category\",\"data\":" + labelJson + "},\"yAxis\":[{\"type\":\"value\"},{\"type\":\"value\"}],\"series\":[{\"name\":\"收入(万元)\",\"type\":\"line\",\"data\":" + revenueJson + "},{\"name\":\"订单数\",\"type\":\"bar\",\"yAxisIndex\":1,\"data\":" + orderJson + "}]}\n"
                + "```\n\n"
                + "## 收入构成\n"
                + "```echarts\n"
                + "{\"title\":{\"text\":\"业务线收入构成\",\"left\":\"center\"},\"tooltip\":{\"trigger\":\"item\"},\"series\":[{\"name\":\"收入占比\",\"type\":\"pie\",\"data\":[{\"name\":\"线上直营\",\"value\":42},{\"name\":\"渠道分销\",\"value\":33},{\"name\":\"企业客户\",\"value\":25}]}]}\n"
                + "```";
    }

    private static ToolResultBlock dynamicParamsMock(Map<String, Object> params) {
        Map<String, Object> values = params == null ? Map.of() : params;
        if (!Set.of("versions", "year").containsAll(values.keySet())) {
            return ToolResultBlock.error("script_exec 拒绝执行: 动态参数模拟脚本只接受 versions 和 year");
        }
        if (!(values.get("versions") instanceof List<?> versions) || versions.isEmpty()
                || versions.size() > 120
                || versions.stream().anyMatch(version -> !(version instanceof String text) || text.isBlank())) {
            return ToolResultBlock.error("script_exec 拒绝执行: versions 必须是包含 1～120 项的非空字符串数组，请先计算动态时间配置");
        }
        if (!(values.get("year") instanceof String year) || year.isBlank()) {
            return ToolResultBlock.error("script_exec 拒绝执行: year 必须是非空字符串单值，例如 2026年，不能使用数组");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        long totalSalesAmount = 0;
        int totalOrderCount = 0;
        for (int index = 0; index < versions.size(); index++) {
            int orderCount = 1000 + index * 120;
            long salesAmount = 100000L + index * 15000L;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("version", versions.get(index));
            row.put("year", year);
            row.put("orderCount", orderCount);
            row.put("salesAmount", salesAmount);
            rows.add(row);
            totalOrderCount += orderCount;
            totalSalesAmount += salesAmount;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scriptId", DYNAMIC_PARAMS_MOCK_ID);
        result.put("mock", true);
        result.put("params", Map.of("versions", new ArrayList<>(versions), "year", year));
        result.put("rows", rows);
        result.put("summary", Map.of("versionCount", versions.size(), "totalOrderCount", totalOrderCount,
                "totalSalesAmount", totalSalesAmount));
        try {
            return ToolResultBlock.text(JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return ToolResultBlock.error("script_exec 拒绝执行: 无法生成动态参数模拟结果");
        }
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    /** Adapter used by the HTTP debug service; keeps registry and container validation in one place. */
    public String executeForDebug(String scriptId, Map<String, Object> params) {
        return resultText(executeScript(scriptId, params, false));
    }

    /** Flow workers already persist ownership and results; use their 30-minute node budget. */
    public String executeForFlow(String scriptId, Map<String, Object> params) {
        return resultText(executeScript(scriptId, params, true));
    }

    private String resultText(ToolResultBlock result) {
        StringBuilder text = new StringBuilder();
        if (result.getOutput() != null) {
            for (Object block : result.getOutput()) {
                if (block instanceof io.agentscope.core.message.TextBlock tb && tb.getText() != null) {
                    text.append(tb.getText());
                }
            }
        }
        return text.toString();
    }

    /** 结构化执行结果: exitCode 来自信封解析; -1 = 未执行到子进程 (拒绝/查表失败/超时强杀)。 */
    public record ScriptExecution(int exitCode, String fullText) {
        public boolean success() {
            return exitCode == 0;
        }
    }

    private static final java.util.regex.Pattern ENVELOPE_EXIT_PATTERN =
            java.util.regex.Pattern.compile("\\[script_exec][^\\n]*?exit=(-?\\d+)");

    /**
     * 结构化执行入口 (Skill 直接执行路径用): 复用 {@link #scriptExec} 全链路 (白名单/容器校验/
     * 下载块短链替换), 只把结果信封解析成 exitCode。执行成功判定 exitCode==0;
     * 拒绝/查表失败等没有信封的场景返回 exitCode=-1。
     */
    public ScriptExecution executeStructured(String scriptId, Map<String, Object> params) {
        String text = executeForDebug(scriptId, params);
        java.util.regex.Matcher m = ENVELOPE_EXIT_PATTERN.matcher(text);
        if (!m.find()) {
            return new ScriptExecution(-1, text);
        }
        int exit;
        try {
            exit = Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            exit = -1;
        }
        return new ScriptExecution(exit, text);
    }

    // ======================================================================
    // Command building (transport abstraction, 与 PythonExecTool.buildCommand 对齐)
    // ======================================================================

    /**
     * 按 sandbox config 决定命令:
     *
     * <ul>
     *   <li>sandbox + remote SSH + shared container: {@code ssh <target> [opts] docker exec -i -e K=V ... <name> python3 <containerPath>}
     *       (dev profile 主路径, 与 python_exec 同链路; Windows JVM 上 python3 不存在, 必须走容器)</li>
     *   <li>sandbox + shared container (无 SSH): {@code docker exec -i -e K=V ... <name> python3 <containerPath>}</li>
     *   <li>local-python-enabled 或无 sandbox: {@code python3 <hostPath>} (Windows 上 exit=9009, 仅作 fallback)</li>
     * </ul>
     *
     * <p><b>env 透传:</b> ssh+docker / local-docker 模式下, ProcessBuilder.environment() 不会透传到
     * 容器内 python3 (ssh 不传 env, docker exec 也不自动继承). 必须用 {@code docker exec -e K=V}
     * 显式传. value 用单引号包裹防远端 shell 元字符 (?, $, 空格等) 被解析. 本地 fork 模式仍走
     * ProcessBuilder.environment() (runProcess 会 putAll).
     *
     */
    private List<String> buildCommand(String hostScriptPath, String containerScriptPath, Map<String, String> env) {
        if (sandbox != null && sandbox.isEnabled() && !isBlank(sandbox.getSharedContainerName())) {
            String container = sandbox.getSharedContainerName();
            List<String> envArgs = new ArrayList<>();
            if (env != null) {
                for (Map.Entry<String, String> e : env.entrySet()) {
                    envArgs.add("-e");
                    // 单引号包裹防 ssh 远端 shell 解析 (?, $, 空格等). env value 不含单引号
                    // (GAUSS_JDBC_URL/USER/PASS/JAR/PYTHONIOENCODING/LC_ALL 均无).
                    envArgs.add("'" + e.getKey() + "=" + e.getValue() + "'");
                }
            }
            if (sandbox.isRemoteDockerEnabled()
                    && !isBlank(sandbox.getRemoteDockerSshTarget())) {
                List<String> cmd = new ArrayList<>();
                cmd.add("ssh");
                if (sandbox.getRemoteDockerSshOptions() != null) {
                    cmd.addAll(sandbox.getRemoteDockerSshOptions());
                }
                cmd.add(sandbox.getRemoteDockerSshTarget());
                cmd.add("docker");
                cmd.add("exec");
                cmd.add("-i");
                cmd.addAll(envArgs);
                cmd.add(container);
                cmd.add("python3");
                cmd.add(containerScriptPath);
                return cmd;
            }
            List<String> cmd = new ArrayList<>();
            cmd.add("docker");
            cmd.add("exec");
            cmd.add("-i");
            cmd.addAll(envArgs);
            cmd.add(container);
            cmd.add("python3");
            cmd.add(containerScriptPath);
            return cmd;
        }
        return List.of("python3", hostScriptPath);
    }

    private static String describeTransport(List<String> cmd) {
        if (cmd.isEmpty()) return "unknown";
        String first = stripExeExt(cmd.get(0));
        if ("ssh".equals(first)) return "ssh+docker";
        if ("docker".equals(first)) return "docker";
        return "host-python";
    }

    private static String stripExeExt(String s) {
        if (s == null) return "";
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        if (name.toLowerCase().endsWith(".exe")) {
            name = name.substring(0, name.length() - 4);
        }
        return name;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ======================================================================
    // 子进程执行
    // ======================================================================

    private ToolResultBlock runProcess(List<String> command,
                                       Map<String, String> env,
                                       Map<String, Object> params,
                                       String scriptId,
                                       int timeoutSeconds,
                                       boolean addFallbackTableCss) {
        long start = System.currentTimeMillis();
        // stdout/stderr 落盘到临时文件, 规避 Windows SSH 管道缓冲 ~4KB 死锁:
        // python3 写满 pipe 后阻塞等读端 drain, 但 Java 端在 waitFor 阻塞不读 pipe, 死锁 -> 超时。
        // 同模式见 SshArtifactIo.read() (memory ssh_artifactio_windows_gotchas)
        Path tmpOut;
        Path tmpErr;
        try {
            tmpOut = Files.createTempFile("scriptexec-out-", ".log");
            tmpErr = Files.createTempFile("scriptexec-err-", ".log");
        } catch (IOException e) {
            return ToolResultBlock.text("script_exec 创建临时文件失败: " + e.getMessage());
        }

        Process p;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectOutput(tmpOut.toFile());
            pb.redirectError(tmpErr.toFile());
            if (env != null) {
                pb.environment().putAll(env);
            }
            p = pb.start();
        } catch (IOException e) {
            cleanup(tmpOut, tmpErr);
            return ToolResultBlock.text(
                    "script_exec 启动失败: " + e.getMessage()
                            + "\n命令: " + String.join(" ", command)
                            + "\n排查: python3 是否在 PATH (plan-b 容器内已预装)");
        }

        // 写 JSON params 到 stdin
        String paramsJson;
        try {
            paramsJson = JSON_MAPPER.writeValueAsString(params);
        } catch (Exception e) {
            paramsJson = "{}";
        }
        try (OutputStream stdin = p.getOutputStream()) {
            stdin.write(paramsJson.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException e) {
            log.warn("script_exec: 写 stdin 失败: {}", e.getMessage());
        }

        boolean finished;
        try {
            finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            String stdout = readTemp(tmpOut);
            String stderr = readTemp(tmpErr);
            long elapsed = System.currentTimeMillis() - start;
            cleanup(tmpOut, tmpErr);
            return ToolResultBlock.text(
                    formatResult(scriptId, -1, elapsed, stdout, stderr,
                            "script_exec 被中断: " + e.getMessage()));
        }
        if (!finished) {
            p.destroyForcibly();
            try {
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
            String stdoutBest = readTemp(tmpOut);
            String stderrBest = readTemp(tmpErr);
            long elapsed = System.currentTimeMillis() - start;
            cleanup(tmpOut, tmpErr);
            return ToolResultBlock.text(
                    formatResult(scriptId, -1, elapsed, stdoutBest, stderrBest,
                            "❌ 超时(" + timeoutSeconds + "s),进程已强制终止. "
                                    + "请核对 script_registry.timeout_seconds；同步执行上限 300s，长任务节点上限 1800s。 "
                                    + "如怀疑脚本死循环, 让开发人员修脚本."));
        }

        String stdout = readTemp(tmpOut);
        stdout = extractDownloads(stdout);
        // 统一样式上移 Java 层 v3: 剥 <script> + <style> 作用域重写(保留脚本个性化)
        // + 兜底皮肤 + 包 unified-table 壳 (docs/202611/脚本表格样式上移hooks层统一方案.md §4.1)
        stdout = ScriptHtmlSanitizer.sanitize(stdout, addFallbackTableCss);
        String stderr = readTemp(tmpErr);
        int exit = p.exitValue();
        long elapsed = System.currentTimeMillis() - start;
        cleanup(tmpOut, tmpErr);
        log.info("script_exec done: scriptId={} exit={} elapsed={}ms stdoutBytes={} stderrBytes={}",
                scriptId, exit, elapsed, stdout.length(), stderr.length());
        return ToolResultBlock.text(formatResult(scriptId, exit, elapsed, stdout, stderr, null));
    }

    // ======================================================================
    // stdout 下载块解析 (方案 A: 见 docs/script-exec-sql-dispatch-and-download-plan.md §4.2)
    // ======================================================================

    /**
     * 扫描 stdout 中的下载块 (DOWNLOAD_META / DOWNLOAD_CONTENT / DOWNLOAD_END, 须行首),
     * 把每个块<b>原位替换</b>成一个完整 HTML 文档包裹的可点击下载链接
     * {@code 📥 <!DOCTYPE html>...<a href="/redirect/download?shortCode=xxx" ...>filename</a>...</html>}
     * (完整文档 + HTML 标签而非 Markdown 链接: Vue 端 v-html 原样透传标签, 不依赖前端
     * Markdown 链接正则; 📥 前缀使气泡不至于被当成整篇 HTML 文档走 iframe srcdoc 路径).
     *
     * <p>块内内容经 {@link DownloadContentService#create} 落 {@code url_shortener} 表
     * (markdown 表自动转 CSV), 只生成短链, <b>既不进 LLM 上下文也不出现在工具结果里</b>.
     * 替换发生在 {@link #formatResult} 拼信封之前, 链接行是 stdout 的一部分 ——
     * /ai/chat 展示链路 (ChatScriptExecResultHook) 只把 stdout 段追加给用户,
     * 落在信封外的链接用户看不到.
     *
     * <p>容错: 缺 END / META 非法 JSON / filename 缺失 -> 保留原文 + log.warn,
     * 不生成链接也不断言失败 (宁可多给 LLM 看原文也不吞数据). 下载落库抛错
     * (如超 5MB) -> 块原位替换成如实报错行.
     */
    private String extractDownloads(String stdout) {
        if (stdout == null || stdout.isEmpty() || downloadContentService == null) {
            return stdout;
        }
        if (!stdout.contains(DOWNLOAD_META_MARKER)) {
            return stdout;
        }
        List<String> lines = new ArrayList<>(List.of(stdout.split("\n", -1)));
        List<String> out = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.startsWith(DOWNLOAD_META_MARKER)) {
                out.add(line);
                continue;
            }
            int end = findDownloadEnd(lines, i);
            String blockText = String.join("\n", lines.subList(i, Math.min(end + 1, lines.size())));
            String filename = null;
            String mimeType = null;
            boolean wellFormed = end > i + 1 && end < lines.size()
                    && lines.get(i + 1).startsWith(DOWNLOAD_CONTENT_MARKER);
            if (wellFormed) {
                Matcher m = DOWNLOAD_META_JSON.matcher(line);
                if (m.matches()) {
                    try {
                        Map<?, ?> meta = JSON_MAPPER.readValue(m.group(1), Map.class);
                        Object f = meta.get("filename");
                        Object mime = meta.get("mimeType");
                        if (f != null && !String.valueOf(f).isBlank()) {
                            filename = String.valueOf(f);
                            mimeType = mime == null ? null : String.valueOf(mime);
                        }
                    } catch (Exception ignore) {
                        // META 非法 JSON -> filename 保持 null, 走下方容错分支
                    }
                }
            }
            if (!wellFormed || filename == null) {
                // 缺 END / CONTENT 未紧跟 META / META 非法: 保留原文, 不生成链接也不断言失败
                log.warn("script_exec 下载块解析失败 (缺 {} 或 META 非法), 保留原文: {}",
                        DOWNLOAD_END_MARKER, abbreviate(blockText));
                if (end == lines.size()) {
                    out.addAll(lines.subList(i, lines.size()));
                    break;
                }
                out.add(line);
                continue;
            }
            // 块内容 = CONTENT 标记行之后到 END 标记行之前 (不含 END 行本身)
            String content = String.join("\n", lines.subList(i + 2, end));
            try {
                String shortCode = downloadContentService.create(content, filename, mimeType);
                String url = downloadContentService.buildDownloadUrl(shortCode);
                out.add("<!DOCTYPE html>");
                out.add("<html>");
                out.add("<head>");
                out.add("    <title></title>");
                out.add("</head>");
                out.add("<body>");
                out.add("<a href=\"" + url + "\" target=\"_blank\" rel=\"noreferrer\" "
                        + "style=\"color:#6366f1;text-decoration:none\">" + filename + "</a>");
                out.add("</body>");
                out.add("</html>");
            } catch (Exception e) {
                log.warn("script_exec 下载内容落库失败: filename={} bytes={}", filename,
                        content == null ? 0 : content.length(), e);
                out.add("📥 下载生成失败: " + e.getMessage() + " (filename=" + filename + ")");
            }
            i = end;
        }
        return String.join("\n", out);
    }

    /**
     * 从 from (含 META 行) 开始找行首 END 标记. 找到返回其下标; 没找到返回 lines.size().
     */
    private static int findDownloadEnd(List<String> lines, int from) {
        for (int j = from + 1; j < lines.size(); j++) {
            if (lines.get(j).startsWith(DOWNLOAD_END_MARKER)) {
                return j;
            }
        }
        return lines.size();
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() <= 200 ? s : s.substring(0, 200) + "...(" + s.length() + " chars)";
    }

    private static String readTemp(Path p) {
        try {
            byte[] bytes = Files.readAllBytes(p);
            String s = new String(bytes, StandardCharsets.UTF_8);
            return s;
        } catch (IOException e) {
            return "(读临时文件失败: " + e.getMessage() + ")";
        }
    }

    private static void cleanup(Path... paths) {
        for (Path p : paths) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignore) {
                // 删除失败不抛
            }
        }
    }

    private static String formatResult(String scriptId, int exit, long elapsedMs,
                                       String stdout, String stderr, String banner) {
        StringBuilder sb = new StringBuilder();
        if (banner != null) {
            sb.append(banner).append("\n\n");
        }
        sb.append("[script_exec] scriptId=").append(scriptId)
                .append("  exit=").append(exit)
                .append("  elapsed=").append(elapsedMs).append("ms\n\n");
        sb.append("─── stdout ─────────────────────────\n");
        sb.append(stdout == null || stdout.isEmpty() ? "(空)\n" : stdout);
        if (!stdout.endsWith("\n")) sb.append("\n");
        if (stderr != null && !stderr.isEmpty()) {
            sb.append("\n─── stderr ─────────────────────────\n");
            sb.append(stderr);
            if (!stderr.endsWith("\n")) sb.append("\n");
        }
        return sb.toString();
    }

    // ======================================================================
    // params_schema / datasources 解析
    // ======================================================================

    /**
     * 解析 params_schema JSON, 取所有声明的参数名.
     */
    private static Set<String> parseParamNames(String paramsSchemaJson) {
        if (paramsSchemaJson == null || paramsSchemaJson.isBlank()) {
            return new LinkedHashSet<>();
        }
        try {
            List<?> list = JSON_MAPPER.readValue(paramsSchemaJson, List.class);
            Set<String> names = new LinkedHashSet<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Object name = m.get("name");
                if (name != null) {
                    names.add(String.valueOf(name));
                }
            }
            return names;
        } catch (Exception e) {
            log.warn("parseParamNames 解析失败: {}", paramsSchemaJson, e);
            return new LinkedHashSet<>();
        }
    }

    /**
     * 检查必填参数是否都传了. 缺失返回参数名列表, 全传返回 null.
     */
    private static String checkRequiredParams(String paramsSchemaJson, Map<String, Object> paramMap) {
        if (paramsSchemaJson == null || paramsSchemaJson.isBlank()) {
            return null;
        }
        try {
            List<?> list = JSON_MAPPER.readValue(paramsSchemaJson, List.class);
            List<String> missing = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Object required = m.get("required");
                if (Boolean.TRUE.equals(required)) {
                    Object name = m.get("name");
                    if (name == null) continue;
                    String n = String.valueOf(name);
                    if (!paramMap.containsKey(n)) {
                        missing.add(n);
                    }
                }
            }
            return missing.isEmpty() ? null : missing.toString();
        } catch (Exception e) {
            log.warn("checkRequiredParams 解析失败: {}", paramsSchemaJson, e);
            return null;
        }
    }

    /**
     * 解析 datasources JSON 数组字符串, 如 ["gauss"] / ["gauss","mysql"].
     */
    @SuppressWarnings("unchecked")
    private static List<String> parseDatasources(String datasourcesJson) {
        if (datasourcesJson == null || datasourcesJson.isBlank()) {
            return Collections.emptyList();
        }
        try {
            List<?> list = JSON_MAPPER.readValue(datasourcesJson, List.class);
            List<String> result = new ArrayList<>();
            for (Object o : list) {
                if (o == null) continue;
                String s = String.valueOf(o).trim().toLowerCase();
                if (!s.isEmpty()) {
                    result.add(s);
                }
            }
            return result;
        } catch (Exception e) {
            throw new IllegalArgumentException("datasources 不是合法 JSON 数组: " + e.getMessage());
        }
    }

    // ======================================================================
    // JDBC URL -> sqlalchemy URL 转换
    // ======================================================================

    /**
     * 从 HikariDataSource 反查 jdbcUrl / username / password, 转 sqlalchemy URL.
     *
     * <pre>
     *   jdbc:mysql://host:port/db?params      -> mysql+pymysql://user:pwd@host:port/db
     *   jdbc:postgresql://host:port/db?params -> postgresql+psycopg2://user:pwd@host:port/db
     *   jdbc:clickhouse://host:port/db?params -> clickhouse+http://user:pwd@host:port/db
     * </pre>
     *
     * <p>密码用 URLEncoder 编码, 处理含 {@code @} / {@code :} / {@code /} 等特殊字符.
     * ClickHouse 端口 8123 是 HTTP 端口, 用 {@code clickhouse+http://} (与 jdbc 对齐).
     */
    private static String toSqlalchemyUrl(DataSource ds, String dsType) {
        if (!(ds instanceof HikariDataSource hikari)) {
            throw new IllegalStateException("数据源 " + dsType + " 不是 HikariDataSource, 实际: "
                    + (ds == null ? "null" : ds.getClass().getName()));
        }
        String jdbcUrl = hikari.getJdbcUrl();
        String username = hikari.getUsername();
        String password = hikari.getPassword();
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("数据源 " + dsType + " jdbcUrl 为空");
        }

        String scheme;
        String rest;
        if (jdbcUrl.startsWith("jdbc:mysql://")) {
            scheme = "mysql+pymysql";
            rest = jdbcUrl.substring("jdbc:mysql://".length());
        } else if (jdbcUrl.startsWith("jdbc:postgresql://")) {
            scheme = "postgresql+psycopg2";
            rest = jdbcUrl.substring("jdbc:postgresql://".length());
        } else if (jdbcUrl.startsWith("jdbc:opengauss://")) {
            scheme = "postgresql+psycopg2";
            rest = jdbcUrl.substring("jdbc:opengauss://".length());
        } else if (jdbcUrl.startsWith("jdbc:clickhouse://")) {
            scheme = "clickhouse+http";
            rest = jdbcUrl.substring("jdbc:clickhouse://".length());
        } else {
            throw new IllegalArgumentException("不支持的 JDBC URL scheme: " + jdbcUrl
                    + " (支持 mysql / postgresql / opengauss / clickhouse)");
        }

        // rest = host:port/db?params; 去掉 query 参数 (sqlalchemy 不需要 useSSL 等)
        int q = rest.indexOf('?');
        String hostDb = q >= 0 ? rest.substring(0, q) : rest;

        String encodedPwd = password == null ? ""
                : URLEncoder.encode(password, StandardCharsets.UTF_8);
        return scheme + "://" + username + ":" + encodedPwd + "@" + hostDb;
    }

    /**
     * 为 openGauss 注入 JDBC 环境变量 (GAUSS_JDBC_URL / GAUSS_USER / GAUSS_PASS / GAUSS_JAR).
     *
     * <p>psycopg2 不支持 openGauss 的 SHA256 SASL 认证 (报 "none of the server's SASL
     * authentication mechanisms are supported"). Python 脚本需用 JPype 调 opengauss-jdbc
     * (与 Java 端同一个驱动, 已在 pom.xml). 详见 {@code docs/table-mertics/test_opengauss_connection.py}.
     *
     * <p>注入的 env vars:
     * <ul>
     *   <li>{@code GAUSS_JDBC_URL} - 原始 JDBC URL (jdbc:postgresql://host:port/db?params)</li>
     *   <li>{@code GAUSS_USER} - 用户名</li>
     *   <li>{@code GAUSS_PASS} - 密码 (明文, 脚本内用完即弃)</li>
     *   <li>{@code GAUSS_JAR} - opengauss-jdbc jar 路径</li>
     * </ul>
     */
    private void injectGaussJdbcEnv(Map<String, String> env, DataSource ds) {
        if (!(ds instanceof HikariDataSource hikari)) {
            throw new IllegalStateException("GaussDB 数据源不是 HikariDataSource: "
                    + (ds == null ? "null" : ds.getClass().getName()));
        }
        String jdbcUrl = hikari.getJdbcUrl();
        String username = hikari.getUsername();
        String password = hikari.getPassword();
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("GaussDB jdbcUrl 为空");
        }
        env.put("GAUSS_JDBC_URL", jdbcUrl);
        env.put("GAUSS_USER", username == null ? "" : username);
        env.put("GAUSS_PASS", password == null ? "" : password);
        env.put("GAUSS_JAR", OPENGAUSS_JAR_PATH);
    }
}
