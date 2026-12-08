# Probe 证据注入 Prompt 瘦身方案（HTML→Prompt 文本视图）

> 2026/12/03 立项。现状：Probe 探测的脚本 stdout 原样拼进 Agent 系统提示与满足度判定 prompt，
> 含大量 HTML 表格标记与包壳，挤占 Agent 轮上下文、稀释注入指令权重。
> 本方案只改 **prompt 侧视图**，用户渲染路径不动。

## 1. 现状链路与问题

### 1.1 stdout 的三层旅程

| 层 | 处理 | 结果 |
|---|---|---|
| ① 脚本原始输出 | — | 可能含完整 HTML（表格/样式/下载链接） |
| ② `ScriptExecTool:919` 出口 | `ScriptHtmlSanitizer.sanitize()` v3：剥 `<script>` + `<style>` 作用域重写 + 兜底皮肤 + **包 unified-table 壳** | `<style>/<script>` 已无，但**表格仍是 HTML 标记**（`<div class="unified-table"><table>…</table></div>`），包壳还**新增**了标记 |
| ③ Probe 证据 → prompt | `ProbeEvidenceMapper.toBundle` 存 stdout 原文 → `EvidenceInjectionHook:133` `结果摘要: ` 拼进 Agent 系统提示；`ProbeSatisfactionJudge.buildPrompt` 放进 ```text 围栏 | **HTML 标记原样进 prompt**，唯一变换是 `\n`→`\\n` |

### 1.2 量级

带统一样式的 HTML 表格，标记+包壳占输出的 30-70%。一次探测往 prompt 塞 10-40K 字符常见；
100K 预算（ProbeBudget E-7）截断兜底但上限过宽，对内网小上下文模型挤压明显。

### 1.3 对比：渲染路径是干净的

用户看到的 answer_partial / 探测段走 script_exec 出口 v3 渲染（样式上移后由前端 v-html 呈现）。
本方案**不动渲染路径**，只给 prompt 一份瘦身视图。

## 2. 输出形态覆盖（拍板要求）

脚本 stdout 经 sanitize 后 prompt 侧需支持三种形态（第四种为退化形态）：

| 形态 | 例子 | prompt 视图 |
|---|---|---|
| **T1 纯表格** | `<div class="unified-table"><table>…</table></div>` | Markdown 管道表（`\|` 行），数据行全保留 |
| **T2 纯文本段落（一段话）** | `<p>本期 defect_density 为 3.1，环比下降…</p>` 或纯文本 | 提取文本段落，顺序保留 |
| **T3 段落+表格混排** | 一段结论 + 后跟表格 | 按文档顺序：文本段落与 Markdown 表交替输出 |
| **T4 无 HTML**（退化形态） | 脚本直接 print 纯文本/markdown 表 | **逐字节透传**（现状等价，不转换） |

附加规则：
- **下载链接行**（`extractDownloads` 产物 `📥 <!DOCTYPE html>…<a href=…>`）：**整体剥离不留**——
  下载短链只在用户渲染路径可见，Agent 无需转述链接（拍板 2026/12/03）
- **表格列数上限**：单表 >16 列时保留前 16 列 + 行尾 `…(共 N 列)` 标记（防超宽表撑爆行宽）
- **表格行数上限**：单表默认只保留前 **20 行**（拍板 2026/12/03），超出时表尾追加提示行
  `…(共 N 行，仅展示前 20 行，如需完整数据请重新调用该脚本)`——让 Agent 知道数据被裁剪
  且可通过重跑脚本获取更多
- **单元格文本**：trim + 内部换行折叠为空格；空单元格输出空串
- **未知 HTML 结构兜底**：解析失败/无 body 内容 → 退化为剥标签取文本（fail-open，宁可多给不吞数据）

## 3. 方案：Prompt 视图转换器（单点复用）

### 3.1 新增 `ProbePromptView`（`v2/probe/PromptStdoutView.java`）

无状态静态工具，jsoup（pom 已有 1.21.2）解析：

```java
public final class PromptStdoutView {
    /** 快速探测: 含 "<table" 或 "<p" 或 "<div" 才走转换; 否则逐字节透传 (T4 零开销) */
    public static String toPromptView(String stdout) { ... }
}
```

转换逻辑（jsoup 解析 body）：
1. 遍历顶层节点按文档顺序：`<table>` → Markdown 管道表；文本节点/`<p>`/`<div>` 纯文本 → 段落行
2. 文本两段之间无内容时压缩空行（连续空行折叠为 1 个）
3. 解析异常/空结果 → 退化为 `Jsoup.parse(stdout).text()` 再保底原文

### 3.2 两个注入点（同一视图，保证 Agent 与判定器看到一致数据）

| 注入点 | 改动 |
|---|---|
| `EvidenceInjectionHook.render()` | `结果摘要: ` 的值从 `e.resultSummary()` 改为 `PromptStdoutView.toPromptView(e.resultSummary())` |
| `ProbeSatisfactionJudge.buildPrompt()` | ```text 围栏内 stdout 同款转换 |

SATISFIED 终局路径（`finalizeProbeSatisfied` 发 `ctx.answerContent` 渲染文本）**不动**——用户看什么不变。

### 3.3 不改动项（明确边界）

- `ProbeEvidence.resultSummary` 仍存 sanitize 后原文（单一真相源，转换是渲染时无状态函数，
  不双载体、不加字段）
- `ScriptHtmlSanitizer` / script_exec 出口 / 渲染链路零改动
- ProbeBudget 100K 截断不动（视图转换在截断之后，输入已有界）

## 4. 开关

```properties
# Probe 证据 prompt 视图瘦身 (2026/12/03): true=注入侧 HTML→文本视图; false=现状原样
harness.a2a.probe.prompt-view.enabled=false
```

- `EvidenceInjectionHook` 构造参数加 `promptViewEnabled`（hook 已有 enabled 开关，同款装配）
- `ProbeSatisfactionJudge` 构造参数加同款；`V2SkillConfig` 装配处从 Environment 读
- dev properties 开 true 验证；内网灰度回退 = 改 false 重启

## 5. 测试

### 5.1 新增 `PromptStdoutViewTest`
- T1 纯 HTML 表格 → Markdown 管道表，行列数据逐格断言
- T2 纯文本段落（`<p>` 包裹 + 裸文本）→ 段落保留
- T3 段落+表格混排 → 顺序保留（段落在前表在后/表在前段在后两例）
- T4 无 HTML → 逐字节透传
- 下载链接行 → 整体剥离（stdout 中不出现 📥 行与链接 HTML）
- 超 16 列 → 前 16 列 + 列数标记
- 超 20 行 → 前 20 行 + `…(共 N 行…请重新调用该脚本)` 提示行
- 病态 HTML（未闭合标签）→ fail-open 不抛异常

### 5.2 改造既有
- `EvidenceInjectionHookTest`：注入结果断言从 HTML 改为视图文本（开关 false 用例保留现状断言）
- `ProbeSatisfactionJudgeTest.promptCarriesQuestionResidualGapsStatusesAndMetrics`：stdout 断言同步

## 6. 验证

1. `mvn test` 全量
2. 本机 8082：mock 脚本输出 HTML 表格 + 一段话混排 → PARTIAL 轮日志抓注入段确认表格已是管道行、无 `<div>/<table>` 标记；判定 prompt 围栏同款
3. T4 形态回归：既有 zhouqi mock（纯文本输出）行为逐字节不变

## 7. 涉及文件清单

| 文件 | 动作 |
|---|---|
| v2/probe/PromptStdoutView.java | 新建（jsoup 转换器） |
| v2/hooks/EvidenceInjectionHook.java | render() 注入点 + 构造参数 |
| v2/probe/ProbeSatisfactionJudge.java | buildPrompt() 注入点 + 构造参数 |
| v2/config/V2SkillConfig.java | 装配读开关 |
| application.properties / application-dev.properties | 开关 |
| test/.../PromptStdoutViewTest.java | 新建 |
| test/.../EvidenceInjectionHookTest.java、ProbeSatisfactionJudgeTest.java | 断言同步 |
