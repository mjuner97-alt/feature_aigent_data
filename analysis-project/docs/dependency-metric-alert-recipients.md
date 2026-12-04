# 依赖指标就绪通知与预警收件配置

生产环境周一至周五按北京时间 09:00 至 17:00 每 20 分钟检查一次，17:00 为最后一轮。当天全部就绪通知发送成功后跳过后续检查。首次发现指标未就绪时立即发预警，后续持续未就绪时，距上次预警满一小时再发。任意一次检查发现全部就绪时直接发送就绪通知。

收件配置存放在 `ai_chat_runtime_config`，与长任务通知名单独立。调度开关关闭、没有启用的预警指标或无有效收件人时跳过发送。调度结果通过 `[DependencyMetricAlert] scheduled check` 日志记录。

| config_key | 用途 | config_value 示例 |
| --- | --- | --- |
| dependency_metric_alert_recipients | 收件人 TO，至少一名有效用户 | user001,user002 |
| dependency_metric_alert_cc_recipients | 抄送人 CC，可为空 | user003,user004 |

两份名单均支持英文逗号、中文逗号、分号、中文分号和换行。去除首尾空白、空项及重复 ID，保留输入顺序；同一 ID 同时配置在收件与抄送中时保留为收件人。

部署前执行 `src/main/resources/db/migration/gauss/V20261106.1__dependency_metric_alert_cc_recipients.sql`，新增空的抄送配置与投递记录的抄送快照列。该脚本不会覆盖已有收件人或抄送人名单。项目当前 Flyway 配置未启用，不能假设启动应用会自动执行该 SQL。执行后按需填写两个配置项并部署后端；名单在每次检查时从数据库读取。

## 英文逗号配置多人但没有全部收到

英文逗号本来就会被拆分，网关收到的结构应为：

```json
{
  "toUserList": ["user001", "user002"],
  "toCCUserList": ["user003", "user004"]
}
```

发送前，应用会对每个 ID 调用人员校验，精确匹配 `developer_pl_person_info` 最新“版本月份”快照中的“统一认证号”。该字段与表中的 `user_id` 列并不相同。人员在历史快照中存在、仅存在于 `user_id` 列或统一认证号填错，均可能导致被过滤。

排查顺序：

1. 检查生产环境配置值，确认使用的是统一认证号。
2. 查看 `[DependencyMetricAlert] resolved recipients=...` 日志。其中 `invalidRecipients` 和 `invalidCcRecipients` 是人员校验剔除的名单；收件人与抄送人跨组重复仅从抄送删除，不算无效 ID。
3. 查看 `dependency_metric_alert_delivery` 中本次的 `recipient_summary`、`cc_recipient_summary`、`status` 和 `error_message`。两个 summary 保存实际发送的有效名单。
4. 如名单完整且网关已接受，但有人未收到，需要凭本次名单和时间排查网关及邮箱投递。网关接受不等同于每个邮箱最终送达。

已有手动检查接口 `GET /api/dependency-metric-alert/check?force=true` 会按相同频率和去重规则真实发送邮件，并返回 `recipients`、`ccRecipients`、`invalidRecipients`、`invalidCcRecipients` 及状态。`force` 仅跳过调度开关，仍限生产环境工作日；不要将它当作只读预览接口。

## 本地验证

```powershell
mvn -q '-Dtest=DependencyMetricAlertServiceTest' test
```

测试覆盖 09:00 首次预警、间隔一小时重复预警、就绪后停止当天检查、就绪邮件发送失败后重试，以及动态日期与邮件正文。

## 预警标题与长任务失败默认抄送

两种邮件标题分别为 `数据依赖指标未就绪预警(yyyy年MM月dd日)` 和 `数据依赖指标全部就绪通知(yyyy年MM月dd日)`。括号内按北京时间的检查日期生成。正文展示检查时间、就绪数量和指标明细，就绪通知同时说明本日指标已全部就绪。

上线前需应用 `V20261203.1__dependency_metric_notification_slots.sql`，增加投递时段字段和同日同时段的去重索引。

自动触发（`AUTO_METRIC`）长任务首次失败通知（包括部分成功）按发送时长任务关联的任务类型精确匹配抄送名单，不按任务名称或报告标题猜测：

| 任务类型名称 | `ai_chat_runtime_config` 配置项 |
| --- | --- |
| 部门报告 | `long_task_department_failure_cc_recipients` |
| 团队报告 | `long_task_team_failure_cc_recipients` |
| 其他类型、类型缺失、源任务已删除或直接执行报告模板 | 不抄送 |

两个配置项初始均为空，留空时不抄送。以后填入实际人员的统一认证号，例如 `user001,user002;user003`；也支持中文逗号、分号及换行。每次发送时读取，去空白、保序去重、剔除无效人员，与实际收件人重复时保留为收件人。首次自动失败通知不使用执行快照中的抄送名单。

该规则同样适用于部门／团队报告的批次执行。批次执行保留对象自身的收件人 TO 名单，首次自动失败时的 CC 按上述任务类型配置读取；对象关闭通知时仍不发送。

部署前执行 `src/main/resources/db/migration/gauss/V20261106.3__long_task_failure_cc_by_report_type.sql` 初始化两个配置项；脚本不会覆盖已有配置。旧配置 `long_task_failure_cc_recipients` 不再用于自动失败通知，也不会自动复制到新配置。此项不影响成功通知、其他触发方式及手动重发时选择的抄送名单。
