package com.agentscopea2a.mapper.gauss;

import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Batch;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Version;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Slide;
import com.agentscopea2a.v2.pptanomaly.PptKeywordConfigController.Entry;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.annotations.Param;

/** 例会材料持久化接口，对应 PptAnomalyMapper.xml 中的配置、批次、识别、分派、反馈和通知 SQL。 */
public interface PptAnomalyMapper {
    /** 过滤后用于 Excel 匹配的页面和分派部门。 */
    record DetailTarget(int page, String title, String departments) {}
    /** 按版本 ID 返回有效事项的匹配字段，按事项 ID 稳定排序。 */
    List<DetailTarget> detailTargets(@Param("id") long id);

    /** 仅供管理操作使用的原件引用及并发控制信息。 */
    record DetailFile(String status, String name, String path, long revision) {}
    /** 按版本 ID 获取当前明细摘要，不存在返回 null。 */
    DetailFile detailFile(@Param("id") long id);
    /** 按版本 ID 读取一次明细 JSON，未导入时返回 null。 */
    String detailContent(@Param("id") long id);
    /** 按版本 ID 和预期修订号保存编辑后的明细 JSON，返回更新行数，零表示状态或修订号已变化。 */
    int updateDetailContent(@Param("id") long id, @Param("revision") long revision, @Param("content") String content);
    /** 按批次 ID 返回删除提交后需清理的明细相对路径。 */
    List<String> detailPaths(@Param("batch") long batch);
    /** 更新指定版本的原名、相对路径、正文和操作人，预期修订号或状态不符时返回零。 */
    int replaceDetails(@Param("id") long id, @Param("revision") long revision, @Param("name") String name,
                       @Param("path") String path, @Param("content") String content, @Param("user") String user);


    /** 判断同一批次是否没有更晚的已识别版本，调用方另行校验当前版本状态。 */
    boolean isLatestAnalyzedVersion(@Param("id") long versionId);

    /** 从版本已保存的页面范围中读取重识别所需的提取文本。 */
    List<AnalysisSlide> reRecognitionSlides(@Param("id") long versionId);

    /** 读取同一版本的已有事项、历史退出事项及反馈和分派修订。 */
    List<com.agentscopea2a.v2.pptanomaly.PptReRecognition.Existing> reRecognitionFindings(@Param("id") long versionId);
    /** 写入重新识别后的事项板块。 */
    int updateRecognizedFindingSection(@Param("id") long findingId, @Param("section") String section);

    /** 查询版本内已占用的最大事项序号，包含退出和人工删除的事项。 */
    int maxFindingSequence(@Param("id") long versionId);

    /** 将不再命中的事项移出当前清单，保留其反馈及其他关联记录。 */
    void archiveReRecognitionFinding(@Param("id") long findingId);
    /** 恢复误移出的手工事项，只更新可见状态和识别修订。 */
    void restoreManualFinding(@Param("id") long findingId, @Param("status") String status);

    /** 更新原事项的命中内容和待办状态，并递增重识别修订号。 */
    void updateReRecognitionFinding(@Param("id") long findingId, @Param("keyword") String keyword,
                                    @Param("keywords") String keywords, @Param("text") String text, @Param("fingerprint") String fingerprint,
                                    @Param("status") String status);
    /** 督办人配置的账号名单、停用名单及账号到督办部门的 JSON 映射。 */
    record FeedbackSupervisorConfig(String userIds, String disabledUserIds, String departmentAssignments) {}

    /** 查询督办人配置，维护事务传入 lock=true 锁定配置行。 */
    FeedbackSupervisorConfig feedbackSupervisorConfig(@Param("lock") boolean lock);

    /** 同步保存督办名单和部门关系，并记录操作人。 */
    int saveFeedbackSupervisors(@Param("ids") String ids, @Param("disabledIds") String disabledIds,
    /** 登记事项的送达时间与反馈截止时间。 */
                                @Param("assignments") String assignments,
                                @Param("user") String user);
    int markFeedbackNotified(@Param("ids") List<Long> ids, @Param("sentAt") java.time.LocalDateTime sentAt,
                             @Param("deadline") java.time.LocalDateTime deadline);

    record ReminderScope(long versionId, String department) {}

    /** 同一责任部门内某个经办账号尚未反馈的事项数。 */
    record PendingCount(String department, String recipient, long pending) {}

    /**
     * 查询指定稿件的催办统计，不限制是否逾期。
     * @param versionId 已识别的材料版本 ID
     * @return 按部门、待办数量降序及账号排列的个人统计
     */
    List<PendingCount> pendingFeedbackCounts(@Param("versionId") long versionId);
    record FeedbackReminder(long findingId, String recipient, int page, String title, java.time.LocalDateTime deadline) {}
    /** 列出达到逾期提醒条件的版本与部门。 */
    List<ReminderScope> dueFeedbackReminderScopes(@Param("now") java.time.LocalDateTime now,
    /** 按版本和部门查询本次应提醒的未反馈经办人。 */
            @Param("weekMinute") int weekMinute);
    List<FeedbackReminder> dueFeedbackReminders(@Param("scope") ReminderScope scope,
    /** 更新待反馈事项最近一次提醒时间。 */
                                               @Param("now") java.time.LocalDateTime now, @Param("weekMinute") int weekMinute);
    int markFeedbackReminded(@Param("ids") List<Long> ids, @Param("sentAt") java.time.LocalDateTime sentAt);
    /** 保存逾期催复通知及本次涉及的事项 ID。 */
    int recordFeedbackReminder(@Param("version") long version, @Param("department") String department,
            @Param("subject") String subject, @Param("body") String body, @Param("to") String to,
            @Param("cc") String cc, @Param("ids") String ids, @Param("status") String status,
            @Param("sentAt") java.time.LocalDateTime sentAt);

    record AssignmentNotice(String eventId, long versionId, long findingId, String recipient,
                            String department, String previousDepartment, String previousHandlers,
                            boolean manualCreation) {}
    /** 登记经办人调整收到的单条待发送通知。 */
    int enqueueAssignmentNotice(@Param("event") String event, @Param("version") long version,
    /** 读取待发送的人工分派通知。 */
            @Param("finding") long finding, @Param("recipient") String recipient,
            @Param("previousDepartment") String previousDepartment, @Param("previousHandlers") String previousHandlers);
    List<AssignmentNotice> pendingAssignmentNotices();
    /** 锁定指定调整事件与收件人的待发送通知。 */
    AssignmentNotice lockAssignmentNotice(@Param("event") String event, @Param("recipient") String recipient);
    /** 记录经办人调整通知的最终处理状态。 */
    int finishAssignmentNotice(@Param("event") String event, @Param("recipient") String recipient,
    /** 将事项标记为删除，同时保留历史记录。 */
                              @Param("status") String status);
    int deleteFinding(@Param("id") long id, @Param("user") String user);

    /** 单个部门的默认收件人和抄送人名单，均为 JSON 数组。 */
    record ReportRecipientsRow(String toJson, String ccJson) {}

    /** 综合列表中的通知配置记录，携带名单所属部门。 */
    record DepartmentReportRecipients(String department, String materialType, String toJson, String ccJson) {}

    /** 查询所有已保存的报告通知配置，供配置页统一展示。 */
    List<DepartmentReportRecipients> allReportRecipients();
    /** 删除指定作用域下的报告收件人配置。 */
    int deleteReportRecipients(@Param("department") String department, @Param("materialTypeId") long materialTypeId);

    /** 按部门名称读取报告通知的默认名单。 */
    ReportRecipientsRow reportRecipients(@Param("department") String department, @Param("versionId") Long versionId);

    /** 新增或更新指定部门的默认收件人和抄送人。 */
    int saveReportRecipients(@Param("department") String department, @Param("materialTypeId") long materialTypeId, @Param("toJson") String toJson,
                             @Param("ccJson") String ccJson);

    /** 一条事项与接收人的通知候选，包含版本、部门及页面定位信息。 */
    record FeedbackNotice(long versionId, long findingId, String recipient, String kind, String title,
                          long linkVersion, int versionNo, String department, int page, String keyword,
                          int assignmentRevision) {}

    /** 查询指定版本尚未记录通知的当前待反馈事项。 */
    List<FeedbackNotice> feedbackNotices(@Param("versionId") long versionId);
    /** 自动通知使用原始文件名和导入时间。 */
    record FeedbackReminderSettings(boolean enabled, String cutoff, int intervalMinutes,
            Integer weeklyStartMinute, Integer weeklyEndMinute, Boolean notificationEnabled) {}
    /** 读取默认逾期提醒配置。 */
    FeedbackReminderSettings feedbackReminderSettings(@Param("id") long id);
    record MaterialReminderSettings(long id, boolean enabled, String cutoff, int intervalMinutes,
            Integer weeklyStartMinute, Integer weeklyEndMinute, Boolean notificationEnabled) {}
    /** 读取各材料类型的提醒设置及有效默认值。 */
    List<MaterialReminderSettings> materialReminderSettings(@Param("ids") List<Long> ids);
    /** 保存材料类型的提醒周期、截止时刻及提醒间隔。 */
    int updateFeedbackReminderSettings(@Param("id") long id, @Param("settings") FeedbackReminderSettings settings);
    /** 更新材料类型的通知总开关和逾期提醒开关。 */
    int updateNotificationSwitches(@Param("id") long id, @Param("enabled") Boolean enabled,
                                   @Param("notificationEnabled") Boolean notificationEnabled);
    record ReminderWindow(boolean daily, Integer startMinute, Integer endMinute) {}
    record MaterialReminderWindow(long configId, boolean daily, int startMinute, int endMinute) {
        public ReminderWindow window() { return new ReminderWindow(daily, startMinute, endMinute); }
    }
    /** 批量查询材料类型配置的提醒时段。 */
    List<MaterialReminderWindow> materialReminderWindows(@Param("ids") List<Long> ids);
    /** 移除旧提醒时段，为整组替换做准备。 */
    int deleteReminderWindows(@Param("id") long id);
    /** 批量保存材料类型新设置的提醒时段。 */
    int insertReminderWindows(@Param("id") long id, @Param("windows") List<ReminderWindow> windows);
    /** 按名称查找材料类型配置。 */
    Long findMaterialTypeConfigId(@Param("name") String name);
    /** 按材料类型名称查找配置 ID。 */
    long materialTypeConfigId(@Param("name") String name);
    /** 锁定材料类型配置，并返回当前名称。 */
    String lockMaterialTypeName(@Param("id") long id);
    /** 按固定顺序锁定材料类型，串行维护共享配置。 */
    List<Long> lockConfigMaterialTypes();
    record SharedConfigType(String groupId, String name, long typeId, String materialType) {}
    /** 列出指定配置类别的共享组成员。 */
    List<SharedConfigType> sharedConfigTypes(@Param("kind") String kind);
    /** 判断指定配置项是否存在共享关联。 */
    boolean isSharedConfigEntry(@Param("id") long id);
    /** 关联共享配置组，传入空值时解除共享。 */
    void setSharedConfigGroup(@Param("kind") String kind, @Param("name") String name,
    /** 材料类型改名后同步批次上的类型名称。 */
                              @Param("typeId") long typeId, @Param("groupId") String groupId);
    int renameBatchMaterialType(@Param("previousName") String previousName, @Param("name") String name);
    /** 判断指定材料版本是否启用自动通知。 */
    boolean materialNotificationsEnabled(@Param("versionId") long versionId);
    /**
     * 发送前复查材料类型的逾期总开关、部门催办开关和提醒时段。
     * @param versionId 材料版本 ID
     * @param department 本次催复的反馈部门
     * @param now 当前北京时间
     * @param weekMinute 本周已过的分钟数
     * @return 当前允许向该部门发送催复时为 true
     */
    boolean materialOverdueReminderAllowed(@Param("versionId") long versionId, @Param("department") String department,
                                           @Param("now") java.time.LocalDateTime now, @Param("weekMinute") int weekMinute);
    /** 列出仍有待发送分析通知的版本。 */
    List<Long> pendingInitialNoticeVersions();

    /** 版本邮件标题信息和所属批次的归档状态，供反馈详情及通知发送共用。 */
    record NoticeMaterial(String fileName, int versionNo, String versionName, boolean hasEarlierSameStage, boolean archived, LocalDateTime autoArchiveAt) {
        /** 返回去掉扩展名并补齐稿件阶段的材料名称。 */
        public String mailLabel() {
            String stage = "初稿".equals(versionName) || "终稿".equals(versionName)
                    ? versionName : versionNo == 1 ? "初稿" : "终稿";
            return fileName.replaceFirst("(?i)\\.pptx$", "")
                    .replaceFirst("[-－](初稿|终稿)$", "") + "-" + stage;
        }
    }
    /** 查询通知标题所需的版本信息和同批次同稿件类型上传历史。 */
    NoticeMaterial noticeMaterial(@Param("versionId") long versionId);
    /** 幂等登记事项与接收人的通知记录，并校验待反馈状态及当前经办关系。 */
    int recordSimulatedNotice(@Param("notice") FeedbackNotice notice, @Param("subject") String subject,
                              @Param("body") String body, @Param("notifiedAt") java.time.LocalDateTime notifiedAt);
    record RecipientNoticeTime(String recipient, java.time.LocalDateTime notifiedAt) {}
    record SentFeedbackMail(String toUsers, String ccUsers, java.time.LocalDateTime sentAt) {}
    record FeedbackMailRecord(long id, long versionId, String department, String subject, String body,
                              String toUsers, String ccUsers, String sentBy, String status,
                              java.time.LocalDateTime sentAt) {}
    record SentMailRow(long id, String batchName, int versionNo, String fileName, String department,
                       String subject, String toUsers, String ccUsers, java.time.LocalDateTime sentAt,
                       PptNotificationType notificationType) {}
    record SentMailFilter(long batchId, String batchName, long versionId, int versionNo) {}
    /** 按筛选条件分页读取已发送通知。 */
    List<SentMailRow> sentMailPage(@Param("batchId") Long batchId, @Param("versionId") Long versionId,
    /** 统计满足当前筛选范围的已发送通知。 */
                                   @Param("notificationType") PptNotificationType notificationType,
                                   @Param("departments") List<String> departments,
                                   @Param("size") int size, @Param("offset") long offset);
    long countSentMails(@Param("batchId") Long batchId, @Param("versionId") Long versionId,
    /** 读取通知记录筛选器可用的批次与版本。 */
                        @Param("notificationType") PptNotificationType notificationType,
                        @Param("departments") List<String> departments);
    List<SentMailFilter> sentMailFilters(@Param("departments") List<String> departments);
    /** 读取指定版本可见部门最近一次分析通知的时间。 */
    java.time.LocalDateTime latestAnalysisNotificationAt(@Param("versionId") long versionId,
                                                         @Param("departments") List<String> departments);
    /** 部门最近一次分析通知和独立的「无需反馈」通知时间。 */
    record AnalysisNotificationTime(long versionId, String department, java.time.LocalDateTime sentAt,
                                    java.time.LocalDateTime noFeedbackSentAt) {}
    /** 按可见版本批量查询，避免反馈列表逐部门查询。 */
    List<AnalysisNotificationTime> analysisNotificationTimes(@Param("versionIds") List<Long> versionIds);
    /** 判断部门是否收过可打开共享反馈页的通知。 */
    boolean hasSentDepartmentNotification(@Param("versionId") long versionId, @Param("department") String department);

    /** 读取版本的邮件历史，排除仍在队列中的报告。 */
    List<FeedbackMailRecord> feedbackMailRecords(@Param("versionId") long versionId,
                                                  @Param("departments") List<String> departments);
    /** 待发送报告队列项，用通知类型区分完成报告、督办报告和零事项通知。 */
    record PendingReport(long id, long versionId, String department, PptNotificationType notificationType) {}
    /**
     * 为未归档且未过期的批次登记待发送的反馈完成报告。
     * @param versionId 材料版本主键
     * @param department 完成反馈的部门
     * @param now 当前北京时间
     * @return 新增待发报告数
     */
    int enqueueCompletionReport(@Param("versionId") long versionId, @Param("department") String department,
                                @Param("now") LocalDateTime now);
    /** 版本锁内按部门登记组织督办报告，避免重复排队。 */
    int enqueueSupervisorReport(@Param("versionId") long versionId, @Param("department") String department);
    /** 查询指定版本材料类型在部门配置中维护的部门，返回去重后的名称。 */
    List<String> configuredFeedbackDepartments(@Param("versionId") long versionId);
    /** 将指定版本的无事项部门批量加入通知队列，返回新增任务数。 */
    int enqueueNoFeedbackNotices(@Param("versionId") long versionId, @Param("departments") List<String> departments);
    /** 读取已满足发送条件的排队邮件。 */
    List<PendingReport> pendingReports();
    /** 版本锁内复查报告是否仍处于待发送状态。 */
    boolean reportPending(@Param("id") long id);
    /** 取消尚未发送且已失去发送条件的报告。 */
    void cancelReport(@Param("id") long id);
    /** 将待发送报告更新为已送达并保存最终正文和收件人。 */
    void markReportSent(@Param("id") long id, @Param("subject") String subject,
    /** 已有的事项通知也可用于识别历史邮件收件人。 */
                                   @Param("body") String body, @Param("toUsers") String toUsers,
                                   @Param("ccUsers") String ccUsers, @Param("sentAt") java.time.LocalDateTime sentAt);
    List<RecipientNoticeTime> previousFeedbackNoticeTimes(@Param("versionId") long versionId, @Param("subject") String subject);
    /** 按版本、部门和主题读取已发送邮件的收件信息。 */
    List<SentFeedbackMail> sentFeedbackMails(@Param("versionId") long versionId, @Param("department") String department,
    /** 保存已送达邮件的正文、收件人、类型和时间。 */
                                             @Param("subject") String subject);
    int recordFeedbackMail(@Param("versionId") long versionId, @Param("department") String department,
                           @Param("subject") String subject, @Param("body") String body, @Param("toUsers") String toUsers,
                           @Param("ccUsers") String ccUsers, @Param("sender") String sender,
                           @Param("notificationType") PptNotificationType notificationType,
                           @Param("sentAt") java.time.LocalDateTime sentAt);
    /** 反馈记录的查询结果，事项 ID 为空时表示材料配置的部门占位行。 */
    record FeedbackRecordRow(long batchId, String batchName, long versionId, int versionNo, String fileName,
                             String recipient, Long findingId, Integer pageNo, String title, String section,
                             String findingDepartments,
                             String status, String noticeKind, java.time.LocalDateTime notifiedAt,
                             java.time.LocalDateTime feedbackAt, boolean recipientCompleted) {}
    /** 读取通知表实际列名，兼容历史表结构中的通知时间字段。 */
    List<String> feedbackNoticeColumns();
    /**
     * 查询反馈事项和部门占位行，供服务层归并并应用部门可见权限。
     * @param user 仅查看自己经办事项时使用的认证号
     * @param admin 是否查询完整事项及材料类型的配置部门
     * @param notices 通知记录表是否可查询
     * @param hasNoticeTime 通知记录表是否含发送时间
     * @param since 版本上传时间下限（含），为空时查询全部
     * @param mineOnly 仅查询认证号对应的个人待反馈事项
     * @return 反馈事项及符合查询范围的部门占位行
     */
    List<FeedbackRecordRow> feedbackRecords(@Param("user") String user, @Param("admin") boolean admin,
                                            @Param("notices") boolean notices, @Param("hasNoticeTime") boolean hasNoticeTime,
                                            @Param("since") java.time.LocalDateTime since, @Param("mineOnly") boolean mineOnly);

    /** PPT 原始文件名和数据库保存的文件路径。 */
    record StoredFile(String name, String path) {}
    /** 识别事项的数据库查询结果。 */
    record FindingRow(long id, int sequence, int page, String title, String chapter, String text, String keyword,
                      String departments, String owner, String status, String relation) {}
    /** 事项主键及历史单一负责人。 */
    record Owner(long id, String userId) {}
    /** 从事项主键定位所属的材料版本。 */
    Long findingVersionId(@Param("id") long id);
    /** 规则识别所需的页面文本和板块归属。 */
    record AnalysisSlide(long id, String title, String texts, String section, String defaultOwner, int pageNo,
                         Integer chapterNumber) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public AnalysisSlide {}
        public AnalysisSlide(long id, String title, String texts, String section, String defaultOwner, int pageNo) {
            this(id, title, texts, section, defaultOwner, pageNo, null);
        }
    }
    /** 导入核对用的页面信息。原件一级章节号独立于可调整的板块，未识别时为 null。 */
    record PageAssignment(int page, String title, String section, boolean skipped, String mode, boolean excluded,
                          boolean departmentRouted, Integer chapterNumber) {
        /** 从页面查询结果读取核对字段和原件章节编号。 */
        @org.apache.ibatis.annotations.AutomapConstructor
        public PageAssignment {}
        /** 未提供章节号时保留页面归属和部门分派状态。 */
        public PageAssignment(int page, String title, String section, boolean skipped, String mode, boolean excluded,
                              boolean departmentRouted) {
            this(page, title, section, skipped, mode, excluded, departmentRouted, null);
        }
        /** 构造未按部门分派、无章节信息的核对页。 */
        public PageAssignment(int page, String title, String section, boolean skipped, String mode, boolean excluded) {
            this(page, title, section, skipped, mode, excluded, false);
        }
    }

    record DepartmentRoutingRow(String department, String sectionMode, String handlerSource, String presetHandlers,
                                String boardHandlers) {}
    record RoutingBoard(long id, String name, Integer sortNo) {}
    /** 读取指定材料类型与部门的归属覆盖规则。 */
    List<DepartmentRoutingRow> departmentRouting(@Param("typeId") long typeId);
    /** 列出参与部门归属设置的正式板块。 */
    List<RoutingBoard> routingBoards(@Param("typeId") long typeId);
    /** 新增或更新部门对材料归属与经办分派的覆盖设置。 */
    int saveDepartmentRouting(@Param("typeId") long typeId, @Param("rule") DepartmentRoutingRow rule);
    /** 删除部门归属覆盖，恢复材料类型的默认规则。 */
    int deleteDepartmentRouting(@Param("typeId") long typeId, @Param("department") String department);
    /** 读取可用于部门自动归属的关键字。 */
    List<DepartmentMapping> routingKeywords(@Param("typeId") long typeId);
    /** 更新页面识别快照里的经办归属数据。 */
    int saveSlideRouting(@Param("id") long versionId, @Param("page") int page,
                         @Param("chapter") Integer chapter, @Param("routed") boolean routed);
    interface IgnoreRule {
        String ruleType();
        String ruleValue();
        String ruleScope();
        boolean enabled();
    }
    record MaterialIgnoreRule(long id, String materialType, String ruleType, String ruleValue, String ruleScope,
                              boolean enabled) implements IgnoreRule {}
    record DepartmentIgnoreRule(String department, String ruleType, String ruleValue, String ruleScope,
                                boolean enabled) implements IgnoreRule {}
    /**
     * 批量校准历史版本的原件章节号，不修改已确认的分派信息。
     * @param versionId 当前版本 ID
     * @param pages 章节号发生变化的页面，不能为空列表
     * @return 更新页数
     */
    int updateSlideChapters(@Param("id") long versionId, @Param("pages") List<PageAssignment> pages);

    /** 正文匹配关键词及其目标部门。 */
    record DepartmentMapping(String keyword, String department) {}
    record DepartmentKeywordHandler(long configId, String keyword, String department, String userId) {}

    /** 创建例会材料批次并记录上传用户。 */
    int createBatch(Map<String,Object> row);
    /** 锁定批次表，串行执行批次名称校验与创建。 */
    void lockBatchCreation();
    /** 检查批次名称是否占用。 */
    boolean batchNameExists(String name);
    /** 记录批次当前使用的材料类型。 */
    int updateBatchMaterialType(@Param("id") long id, @Param("materialType") String materialType);
    record MaterialNotificationConfig(long id, int fields) {}
    record VersionNotificationContent(int fields, String newsUrl, String detailUrl, String contactImageDataUrl,
                                      String feedbackUrl, boolean cloudDocFeedback) {}
    /** 读取上传时生效的材料类型 ID 和通知选项。 */
    MaterialNotificationConfig materialNotificationConfig(@Param("batchId") long batchId);
    /** 汇总版本附加信息和收件部门的云文档反馈地址。 */
    VersionNotificationContent versionNotificationContent(@Param("versionId") long versionId,
                                                          @Param("department") String department);
    /** 组织督办报告的部门收件人列表与可选云文档地址。 */
    record SupervisorReportSettings(String supervisorIds, String feedbackUrl) {}
    /** 在通知总开关与督办选项启用时读取该部门的督办人和反馈地址。 */
    SupervisorReportSettings supervisorReportSettings(@Param("versionId") long versionId,
                                                       @Param("department") String department);
    /** 查询材料批次列表。 */
    List<Batch> batches();
    /**
     * 按主键读取分析稿所属批次名称。
     * @param id 材料批次 ID
     * @return 批次名称，批次不存在时返回 null
     */
    String reportBatchName(@Param("id") long id);
    /** 汇总各批次最新版本、文件名称及识别状态。 */
    List<com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.BatchSummary> batchSummaries();

    /** 查询材料批次当前使用的类型名称。 */
    String batchMaterialType(@Param("id") long batchId);
    /** 读取指定材料类型下维护的忽略规则。 */
    List<MaterialIgnoreRule> materialIgnoreRules(@Param("materialType") String materialType);
    /** 保存一条材料类型级的忽略条件。 */
    int insertMaterialIgnoreRule(@Param("rule") MaterialIgnoreRule rule);
    /** 清空指定材料类型的忽略规则。 */
    int deleteMaterialIgnoreRules(@Param("materialType") String materialType);
    /** 材料类型改名时迁移对应的忽略规则。 */
    int renameMaterialIgnoreRules(@Param("previousName") String previousName, @Param("name") String name);
    /** 读取部门覆盖后可用的忽略规则。 */
    List<DepartmentIgnoreRule> departmentIgnoreRules(@Param("departments") List<String> departments);
    /** 查询哪些部门覆盖了材料类型的忽略规则。 */
    List<String> departmentIgnoreRuleOverrides();
    /** 读取已启用关键字经办人的部门。 */
    List<String> keywordHandlerDepartments();
    /** 登记部门使用关键字经办人的开关。 */
    void enableDepartmentKeywordHandlers(@Param("department") String department);
    /** 移除该部门的关键字经办人启用配置。 */
    void disableDepartmentKeywordHandlers(@Param("department") String department);
    /** 为部门保存一条自定义忽略条件。 */
    int insertDepartmentIgnoreRule(@Param("rule") DepartmentIgnoreRule rule);
    /** 清空部门的自定义忽略规则。 */
    int deleteDepartmentIgnoreRules(@Param("department") String department);
    /** 锁定批次记录，串行分配该批次的新版本号。 */
    Long lockBatch(@Param("id") long id);

    /**
     * 设置批次的归档状态，不修改版本和反馈内容。
     * @param id 批次主键
     * @param archived 是否归档
     * @return 更新的批次数
     */
    int setBatchArchived(@Param("id") long id, @Param("archived") boolean archived);

    /**
     * 清除归档批次待发的自动反馈完成邮件，保留发送历史。
     * @param id 批次主键
     * @return 取消的待发邮件数
     */
    int cancelBatchCompletionReports(@Param("id") long id);

    /**
     * 为新稿重置计时并恢复自动归档的批次，保留手动归档。
     * @param id 已加锁的批次主键
     * @param deadline 新稿上传满五天的北京时间
     * @return 更新行数，手动归档时为零
     */
    int scheduleBatchArchive(@Param("id") long id, @Param("deadline") LocalDateTime deadline);

    /**
     * 按到期顺序读取待归档批次。
     * @param now 本轮扫描北京时间
     * @return 最多一百个批次主键
     */
    List<Long> dueArchiveBatches(@Param("now") LocalDateTime now);

    /**
     * 在批次锁内复核期限并标记自动归档，保留期限以区别于人工归档。
     * @param id 批次主键
     * @param now 本轮扫描北京时间
     * @return 已归档或上传新稿导致期限改变时返回零，否则返回一
     */
    int archiveBatchIfDue(@Param("id") long id, @Param("now") LocalDateTime now);

    /** 按固定顺序锁定待处理批次的全部材料版本。 */
    List<Long> lockBatchVersions(@Param("id") long id);
    /** 按固定顺序锁定待处理批次的全部事项。 */
    List<Long> lockBatchFindings(@Param("id") long id);
    /** 删除批次内版本的待反馈通知记录。 */
    void deleteBatchFeedbackNotices(@Param("id") long id);
    /** 删除批次内所有事项的反馈数据。 */
    void deleteBatchFindingFeedback(@Param("id") long id);
    /** 删除批次内事项的分派变更记录。 */
    void deleteBatchAssignmentChanges(@Param("id") long id);
    /** 删除批次内所有版本的材料事项。 */
    void deleteBatchFindings(@Param("id") long id);
    /** 删除批次内所有版本的页面记录。 */
    void deleteBatchSlides(@Param("id") long id);
    /** 删除批次内版本的邮件记录和待发送报告。 */
    void deleteBatchMailRecords(@Param("id") long id);
    /** 删除指向该批次版本的反馈详情链接。 */
    void deleteBatchDetailLinks(@Param("id") long id);
    /** 在子记录清理完成后删除该批次的材料版本。 */
    void deleteBatchVersions(@Param("id") long id);
    /** 删除已完成子记录清理的材料批次。 */
    void deleteBatch(@Param("id") long id);
    /** 查询同一批次已有的最大版本号。 */
    int maxVersion(@Param("id") long id);
    /** 保存材料版本元数据及原件相对存储路径，并回填版本主键。 */
    int createVersion(Map<String,Object> row);
    /** 按版本号倒序查询批次中的材料版本。 */
    List<Version> versions(@Param("id") long id);
    /** 当前用户在材料版本中的任务及待反馈数量。 */
    record VersionWork(long id, long batchId, int versionNo, String versionName, String fileName,
                       String batchName, long total, long mine, long myPending) {}
    /** 版本板块负责人和对应事项数量。 */
    record SectionWork(String section, String ownerUserId, long total) {}
    /** 按当前用户汇总各版本的本人事项及待反馈数量。 */
    List<VersionWork> versionWork(@Param("user") String user);
    /** 旧通知在最新已识别版本中的事项定位结果。 */
    record LatestFeedbackLink(long versionId, int versionNo, Long findingId, boolean titlePresent) {}
    /** 解析通知所指事项在最新已识别版本中的对应位置。 */
    LatestFeedbackLink latestFeedbackLink(@Param("version") long version, @Param("finding") Long finding,
                                         @Param("user") String user, @Param("admin") boolean admin);
    /** 统计指定版本各板块的负责人和事项数量。 */
    List<SectionWork> sectionWork(@Param("id") long id);
    /** 读取版本上传用户，用于上传人权限校验。 */
    String versionUploader(@Param("id") long id);

    /** 查询结果汇总中各事项对应的经办人。 */
    Long versionBatchId(@Param("id") long id);
    /** 一次反馈的判断、说明及提交用户。 */
    record FeedbackNote(String judgement, String explanation, String userId) {}
    /** 查找同标题与部门的历史反馈记录。 */
    FeedbackNote previousFeedback(@Param("id") long id);

    /** 同批次可选的历史稿，按版本号倒序显示。 */
    record FeedbackReuseVersion(long id, int versionNo, String versionName) {}
    /**
     * 查询当前事项之前的已识别版本，包括尚无可复用反馈的稿件。
     * @param id 当前事项 ID
     * @return 按版本号倒序排列的历史版本
     */
    List<FeedbackReuseVersion> feedbackReuseVersions(@Param("id") long id);
    /** 历史反馈候选及定位 PPT 原页所需的版本和页码。 */
    record FeedbackReuseRow(long findingId, long versionId, int versionNo, int pageNo, String chapter,
                            String department, String explanation, LocalDateTime createdAt, String handlerFeedback,
                            String userId) {}
    /**
     * 在同批次历史已识别版本中读取同责任部门的可复用反馈。
     *
     * @param id 当前编辑的事项 ID
     * @param source 来源事项 ID，传空时读取所有可复用候选
     * @param version 指定历史版本 ID，未指定时按来源事项定位或默认上一已识别版本
     * @return 按 PPT 页码排序的反馈来源
     */
    List<FeedbackReuseRow> feedbackReuseCandidates(@Param("id") long id, @Param("source") Long source,
                                                   @Param("version") Long version);
    /** 读取指定事项最新提交的一次反馈。 */
    FeedbackNote latestFeedback(@Param("id") long id);

    /** 反馈内容及其校验所需的归属和重识别修订号。 */
    record FeedbackState(int assignmentRevision, Long id, String judgement, String explanation, String userId,
                         String handlerFeedback, int recognitionRevision) {}

    record FeedbackRevision(long id, int assignmentRevision, String judgement, String explanation,
                            String userId, java.time.LocalDateTime createdAt, String department, boolean active) {}

    /** 读取当前归属下的反馈，也用于查看重识别移出的事项。 */
    FeedbackState feedbackState(@Param("id") long id);

    record ResultFeedback(long findingId, String judgement, String explanation, String handlerFeedback) {}
    /** 读取结果报告需要的事项反馈内容。 */
    List<ResultFeedback> resultFeedback(@Param("id") long versionId, @Param("findingIds") Set<Long> findingIds);

    /** 分栏数据；旧记录未分栏时返回汇总说明。 */
    record FeedbackLayoutRow(long findingId, String handlerFeedback, String explanation) {}
    /** 批量读取版本内当前事项的最新分栏布局。 */
    List<FeedbackLayoutRow> feedbackLayouts(@Param("id") long versionId, @Param("findingIds") Set<Long> findingIds);
    /** 只写入分栏布局，保留原反馈内容、提交时间和作者。 */
    int saveFeedbackLayout(@Param("id") long feedbackId, @Param("layout") String layout);

    /** 读取指定反馈位置的全部历史修订。 */
    List<FeedbackRevision> feedbackRevisions(@Param("id") long id);

    record FindingAssignment(long id, int page, String department, String departments,
                             int revision, String status, String handlerOverride) {}

    /** 调整操作持有版本锁，并锁定目标事项以读取一致的经办快照。 */
    FindingAssignment findingAssignment(@Param("version") long version, @Param("id") long id);

    /** 按配置顺序读取事项经办人。 */
    List<String> assignmentHandlers(@Param("id") long id);

    /** 批量查询指定事项中已完成反馈的经办人。 */
    List<ResultHandler> completedFeedbackHandlers(@Param("findingIds") Set<Long> findingIds);

    /** 登记指定事项的经办人首次完成反馈的时间。 */
    void markHandlerFeedbackComplete(@Param("id") long id, @Param("user") String user);

    /** 事项重新开放反馈时，清空当前经办人的完成时间。 */
    void resetHandlerFeedbackCompletion(@Param("id") long id);

    /** 删除指定事项中不在新名单内的经办人记录。 */
    void deleteRemovedAssignmentHandlers(@Param("id") long id, @Param("handlers") List<String> handlers);

    /** 清空旧经办人，为写入新的分派名单做准备。 */
    int deleteAssignmentHandlers(@Param("id") long id);

    /** 补齐经办人关联，保留已有记录及其反馈完成时间。 */
    int addAssignmentHandler(@Param("id") long id, @Param("user") String user);

    /**
     * 批量补齐关联并保存事项内的展示顺序，保留个人反馈完成时间。
     * @param id 事项主键
     * @param handlers 非空且去重的经办人账号列表，按展示顺序排列
     * @return 插入或更新的关联数
     */
    int saveHandlerOrder(@Param("id") long id, @Param("handlers") List<String> handlers);

    /** 已通过跨稿标题及分页校验的经办人排序来源。 */
    record HandlerOrderPair(long findingId, long priorId) {}

    /** 按非空的目标与来源事项列表 pairs 批量继承共用账号顺序，返回更新的关联数。 */
    int carryHandlerOrder(@Param("pairs") List<HandlerOrderPair> pairs);

    /** 清除旧版单人负责人记录，并将补齐经办人的事项转为待反馈。 */
    int prepareFindingHandlerChange(@Param("id") long id);

    /** 更新事项的责任部门和归属状态。 */
    int updateFindingAssignment(@Param("id") long id, @Param("department") String department,
                                @Param("departments") String departments, @Param("revision") int revision,
                                @Param("status") String status);

    /** 记录调整事项归属和经办人的历史。 */
    int recordAssignmentChange(@Param("id") long id, @Param("revision") int revision,
                               @Param("previousDepartment") String previousDepartment,
                               @Param("department") String department,
                               @Param("previousHandlers") String previousHandlers,
                               @Param("handlers") String handlers, @Param("user") String user);

    /** 新增事项时用于排除已占用页面的部门归属，兼容旧版自动部门列表。 */
    record AssignedPage(int page, String department, String departments) {}

    /**
     * 批量读取有效事项归属，避免逐页检查和加载事项正文。
     * @param version 材料版本 ID
     * @return 已有事项的页码、当前反馈部门及自动部门列表
     */
    List<AssignedPage> assignedPages(@Param("version") long version);

    /** 检查同版本、同页的指定部门是否已存在其他有效事项。 */
    boolean assignmentExists(@Param("version") long version, @Param("page") int page,
                             @Param("department") String department, @Param("departments") String departments,
                             @Param("exclude") long exclude);

    /** 无原文时用一个空格保留 source_text 的非空约束。 */
    long createManualFinding(@Param("version") long version, @Param("page") int page,
                             @Param("department") String department, @Param("departments") String departments);
    /** 为指定版本的板块分配负责人。 */
    int assignSection(@Param("id") long id, @Param("section") String section,
                      @Param("user") String user);
    /** 读取 PPT 原件的原始文件名及存储路径。 */
    StoredFile file(@Param("id") long id);
    /** 统计版本中已解析的页面数量。 */
    long slideCount(@Param("id") long id);
    /** 判断版本是否存在待重新解析的历史跳过页面。 */
    boolean hasSkippedSlides(@Param("id") long id);
    /** 将版本标记为识别失败。 */
    int markFailed(@Param("id") long id);
    /** 按识别序号查询指定版本的事项。 */
    List<FindingRow> findings(@Param("id") long id);

    /** 限定到指定页面后读取有效的材料事项。 */
    List<FindingRow> findingsOnPage(@Param("id") long id, @Param("page") int page);

    record FindingDepartmentStatus(String departments, String status) {}
    /** 读取有效事项的部门和反馈状态，用于按部门汇总。 */
    List<FindingDepartmentStatus> findingDepartmentStatuses(@Param("id") long id);
    /** 结果汇总使用的事项与经办人关系。 */
    record ResultHandler(long findingId, String userId) {}
    /** 查询结果汇总中各事项对应的经办人。 */
    List<ResultHandler> resultHandlers(@Param("id") long id);

    /** 批量读取详情页已通过权限检查的事项经办人。 */
    List<ResultHandler> visibleFindingHandlers(@Param("id") long versionId, @Param("findingIds") Set<Long> findingIds);
    /** 查询指定用户在版本中负责的事项主键。 */
    List<Long> recipientFindingIds(@Param("version") long versionId, @Param("user") String userId);
    /** 查询当前经办人在同一版本中受分派事项的责任部门。 */
    List<String> recipientFindingDepartments(@Param("version") long versionId, @Param("user") String userId);
    /** 判断用户是否属于当前事项的反馈接收人。 */
    boolean isFindingRecipient(@Param("id") long id, @Param("user") String userId);
    /** 读取事项自动识别的部门 JSON。 */
    String findingDepartments(@Param("id") long id);
    /** 按标题及部门维护的经办人配置。 */
    record TitleHandler(String title, String department, String userId) {}
    /** 标题下的明细分组及链接配置。 */
    record TitleDetailLink(int detailNo, String detailName, String linkName, String url) {}
    /** 按明细和链接顺序读取标题的明细链接配置。 */
    List<TitleDetailLink> titleDetailLinks(@Param("title") String title, @Param("typeId") long typeId);
    /** 通过事项标题匹配明细链接，优先采用完整标题配置。 */
    List<TitleDetailLink> findingDetailLinks(@Param("id") long id);
    /** 删除指定标题下的全部明细链接。 */
    int deleteTitleDetailLinks(@Param("title") String title, @Param("typeId") long typeId);
    /** 在标题改名时同步更新明细链接所属标题。 */
    int renameTitleDetailLinks(@Param("original") String original, @Param("title") String title, @Param("typeId") long typeId);
    /** 保存标题下指定明细分组的一条链接。 */
    int insertTitleDetailLink(@Param("title") String title, @Param("linkNo") int linkNo,
                              @Param("link") TitleDetailLink link, @Param("typeId") long typeId);
    /** 读取标题、部门与经办人的配置关系。 */
    List<TitleHandler> titleHandlers(@Param("typeId") long typeId);
    /** 锁定标题配置记录，协调标题及经办人配置的并发修改。 */
    List<Long> lockConfiguredTitle(@Param("title") String title, @Param("typeId") long typeId);
    /** 保存一个标题在指定部门下的经办人。 */
    int insertTitleHandler(@Param("title") String title, @Param("department") String department, @Param("user") String user, @Param("typeId") long typeId);
    /** 清除指定标题的全部经办人配置。 */
    int deleteTitleHandlers(@Param("title") String title, @Param("typeId") long typeId);
    /** 删除指定标题与用户的经办关系。 */
    int deleteTitleHandler(@Param("title") String title, @Param("user") String user, @Param("typeId") long typeId);
    /** 在标题改名时同步更新经办人配置。 */
    int renameTitleHandlers(@Param("original") String original, @Param("title") String title, @Param("typeId") long typeId);
    /** 按识别出的部门创建事项并记录内容指纹及反馈状态。 */
    int createDepartmentFinding(@Param("version") long version, @Param("slide") long slide,
                               @Param("sequence") int sequence, @Param("title") String title,
                               @Param("section") String section, @Param("text") String text,
                               @Param("keyword") String keyword, @Param("keywords") String keywords, @Param("departments") String departments,
                               @Param("department") String department, @Param("status") String status,
                               @Param("fingerprint") String fingerprint);
    /** 为版本中的指定事项保存经办人快照。 */
    int addFindingHandler(@Param("version") long version, @Param("sequence") int sequence, @Param("user") String user);
    /** 查找最新已识别版本中可按标题配置补充分派的版本。 */
    List<Long> unassignedTitleVersions(@Param("title") String title);
    /** 按标题和部门将经办人分配给指定版本的待分派事项。 */
    int assignUnassignedTitleFindings(@Param("version") long version, @Param("title") String title);
    /** 将已补齐经办人的待分派事项改为待反馈。 */
    int markAssignedTitleFindingsPending(@Param("version") long version);
    /** 读取指定版本和页码的页面元数据。 */
    Slide slide(@Param("id") long id, @Param("page") int page);
    /** 查询事项及其负责人，供反馈写入权限校验。 */
    Owner owner(@Param("id") long id);
    /** 读取事项所属版本和负责人，供反馈历史访问校验。 */
    Owner findingOwner(@Param("id") long id);
    /** 新增一次事项反馈，保存判断、说明及反馈用户。 */
    int feedback(@Param("id") long id, @Param("judgement") String judgement, @Param("departments") String departments,
                 @Param("explanation") String explanation, @Param("user") String user,
                 @Param("handlerFeedback") String handlerFeedback);
    /** 更新事项的反馈处理状态。 */
    int findingStatus(@Param("id") long id, @Param("status") String status);
    /** 读取数据库中的标题解析模式及表格行范围配置。 */
    List<Entry> scopes(@Param("typeId") long typeId);
    /** 读取指定标题下的匹配与扫描规则。 */
    List<com.agentscopea2a.v2.pptanomaly.PptScanRule> scanRules(@Param("typeId") long typeId);
    /** 删除指定标题的旧扫描规则。 */
    int deleteScanRules(@Param("title") String title, @Param("typeId") long typeId);
    /** 保存指定标题下的一条扫描规则。 */
    int insertScanRule(@Param("rule") com.agentscopea2a.v2.pptanomaly.PptScanRule rule, @Param("typeId") long typeId);
    /** 标题改名时同步移动匹配扫描规则。 */
    int renameScanRules(@Param("original") String original, @Param("title") String title, @Param("typeId") long typeId);
    /** 保存解析页面，兼容更新历史跳过页面的提取结果。 */
    int createSlide(@Param("id") long id, @Param("page") int page, @Param("title") String title, @Param("texts") String texts, @Param("render") String render, @Param("mode") String mode);
    /** 锁定材料版本并读取状态，协调识别、分派和通知操作。 */
    String lockVersion(@Param("id") long id);

    String importBoardHandlers(@Param("id") long id);

    Long importMaterialTypeId(@Param("id") long id);

    int saveImportBoardHandlers(@Param("id") long id, @Param("handlers") String handlers);
    /** 读取版本当前的上传、确认或识别状态。 */
    String versionStatus(@Param("id") long id);
    /** 统计指定版本的识别事项数量。 */
    int findingCount(@Param("id") long id);
    /** 清除版本已有事项，供识别重建使用。 */
    int deleteFindings(@Param("id") long id);
    /** 读取参与识别的页面文本、板块和默认联系人。 */
    List<AnalysisSlide> analysisSlides(@Param("id") long id);
    /** 按页码查询页面标题、板块归属及跳过标记。 */
    List<PageAssignment> pageAssignments(@Param("id") long id);
    /** 标题和默认板块的映射。 */
    record TitleSection(String title, String section) {}
    /** 读取标题到板块的默认映射。 */
    List<TitleSection> titleSections(@Param("typeId") long typeId);
    /** 将匹配到的标题板块映射固化到当前版本页面。 */
    int snapshotSections(@Param("id") long id);
    /** 合并配置及历史版本中的板块，供导入确认选择。 */
    List<String> importSections(@Param("id") long id);
    /** 保存当前版本页面的板块、联系人和跳过标记。 */
    int setPageAssignment(@Param("id") long id, @Param("page") int page,
    /** 保存页面采用的识别方式和对应规则参数。 */
                          @Param("section") String section, @Param("owner") String owner, @Param("skip") boolean skip);
    int updatePageRecognition(@Param("id") long id, @Param("page") int page, @Param("title") String title,
                              @Param("texts") String texts, @Param("mode") String mode);
    /** 首次保存标题的默认板块归属，已有映射保留原值。 */
    int rememberSection(@Param("title") String title, @Param("section") String section, @Param("typeId") long typeId);
    /** 首次保存上传确认的识别范围，保留已有的范围和表格参数。 */
    int rememberScope(@Param("title") String title, @Param("mode") String mode, @Param("typeId") long typeId);
    /** 读取标题已保存的默认板块归属。 */
    String rememberedSection(@Param("title") String title, @Param("typeId") long typeId);
    /** 确保正式板块配置存在。 */
    int ensureBoard(@Param("section") String section, @Param("typeId") long typeId);
    /** 保存或更新板块默认联系人。 */
    int rememberBoardOwner(@Param("section") String section, @Param("owner") String owner, @Param("typeId") long typeId);
    /** 板块及其默认联系人。 */
    record BoardOwner(String name, String owner) {}
    /** 查询板块默认联系人配置。 */
    List<BoardOwner> boardOwners(@Param("typeId") long typeId);
    /** 板块名称及其章节归属序号。 */
    record BoardSection(String name, Integer sortNo) {}
    /** 读取板块的章节序号映射，未配置的板块 sort_no 为空。 */
    List<BoardSection> boardSections(@Param("typeId") long typeId);
    /** 锁定材料类型下的全部板块行，供章节序号唯一性校验与写入使用。 */
    List<Long> lockBoardSections(@Param("typeId") long typeId);
    /** 按章节序号取板块名，章节号超界或板块未配序号时返回空。 */
    String boardSectionBySortNo(@Param("typeId") long typeId, @Param("sortNo") int sortNo);
    /** 材料类型行及其板块归属模式。 */
    record MaterialTypeMode(long id, String name, String sectionMode, int notificationFields) {}
    /** 读取全部材料类型的板块归属模式。 */
    List<MaterialTypeMode> materialTypeSectionModes();
    /** 读取单个材料类型的板块归属模式，NULL 表示标题预设。 */
    String materialTypeSectionMode(@Param("typeId") long typeId);
    /** 保存材料类型的板块归属模式，标题预设写回 NULL。 */
    int updateMaterialTypeSectionMode(@Param("id") long id, @Param("sectionMode") String sectionMode);
    /** 保存材料类型的通知选项位掩码。 */
    int updateMaterialTypeNotificationFields(@Param("id") long id, @Param("fields") int fields);
    /** 读取材料类型的通知选项位掩码。 */
    int materialTypeNotificationFields(@Param("id") long id);
    /** 保存板块的章节序号，标题预设模式写回 NULL。 */
    int updateBoardSortNo(@Param("typeId") long typeId, @Param("name") String name, @Param("sortNo") Integer sortNo);
    /** 固化单页解析得到的章节归属板块，供确认导入和重识别读取。 */
    int updateSlideSection(@Param("id") long id, @Param("page") int page, @Param("section") String section);
    /** 按板块和联系人统计当前版本的导入分派结果。 */
    List<SectionWork> importOwners(@Param("id") long id);
    /** 读取部门关键词及其目标部门配置。 */
    List<DepartmentMapping> departments();
    /** 读取材料分析所需的部门关键字配置。 */
    List<DepartmentKeywordHandler> analysisDepartmentKeywords(@Param("versionId") long versionId);
    /** 列出指定材料类型下配置过关键字的部门。 */
    List<String> keywordDepartmentsForMaterialType(@Param("materialType") String materialType);
    /** 按配置顺序读取关键字经办人。 */
    List<DepartmentKeywordHandler> departmentKeywordHandlers(@Param("configIds") List<Long> configIds);
    record DepartmentKeywordMaterialType(long configId, String name) {}
    /** 读取部门关键字关联的材料类型。 */
    List<DepartmentKeywordMaterialType> departmentKeywordMaterialTypes(@Param("configIds") List<Long> configIds);
    /** 解除部门关键字已有的材料类型关联。 */
    void deleteDepartmentKeywordMaterialTypes(@Param("id") long id);
    /** 保存部门关键字与材料类型的关联。 */
    void insertDepartmentKeywordMaterialTypes(@Param("configId") long configId, @Param("typeIds") List<Long> typeIds);
    /** 创建部门关键字配置并回填主键。 */
    int createDepartmentKeyword(Map<String, Object> row);
    /** 检查同部门关键字在目标材料类型间是否冲突。 */
    boolean hasOverlappingDepartmentKeyword(@Param("id") Long id, @Param("name") String name,
    /** 判断材料类型是否仍被部门关键字引用。 */
                                            @Param("typeIds") List<Long> typeIds);
    boolean hasDepartmentKeywordsForMaterialType(@Param("id") long id);
    /** 清除部门关键字关联的经办人。 */
    void deleteDepartmentKeywordHandlers(@Param("id") long id);
    /** 按选中的顺序批量写入关键字经办人。 */
    void insertDepartmentKeywordHandlers(@Param("configId") long configId, @Param("userIds") List<String> userIds);
    /** 将材料版本标记为已完成识别。 */
    int markAnalyzed(@Param("id") long id);
    /** 标记导入确认快照已生成，后续发布只读取本版本事项。 */
    int markImportConfirmed(@Param("id") long id);
    /** 读取同一批次中版本号紧邻的上一版本。 */
    Long previous(@Param("id") long id);
    /** 读取当前版本之前最近一次已完成识别的版本。 */
    Long previousAnalyzed(@Param("id") long id);
    /** 跨版本匹配快照。章节材料按核对板块隔离，同名页不跨章节继承。无事项页也参与人工事项定位。 */
    record CarryRow(long versionId, long slideId, int pageNo, String titleKey, Long findingId,
                    String department, boolean manual, String status,
                    Integer revision, Long feedbackId, String handlerFeedback, String explanation,
                    String keywords, String keyword, String fingerprint, String judgement,
                    String author, java.time.LocalDateTime feedbackTime, String chapterScope) {}
    /**
     * 读取发布时已锁定的两版页面和事项，包含未反馈的候选以防误判唯一性。
     * @param id 待发布版本 ID
     * @param previous 上一已识别版本 ID
     * @return 两版匹配快照，未命中事项的页面保留空事项 ID
     */
    List<CarryRow> carryRows(@Param("id") long id, @Param("previous") long previous);
    /** 调整经办人时，返回版本 id 中的 targetId 事项和上一稿 previous 同 department 的候选，其他页仅带标题用于分页判断。 */
    List<CarryRow> refillRows(@Param("id") long id, @Param("previous") long previous,
                              @Param("targetId") long targetId, @Param("department") String department);
    /** 仅供重名页面消歧的原始识别文本。 */
    record CarryText(long slideId, String title, String texts) {}
    /**
     * 按页面主键批量读取存在歧义的页面正文。
     * @param ids 需要比对的非空页面 ID 集合
     * @return 页面标题及识别文本片段
     */
    List<CarryText> carryTexts(@Param("ids") Set<Long> ids);
    /** 标记新版补建的人工事项，已有自动事项保留新稿分派。 */
    void keepCarriedManualFinding(@Param("id") long findingId, @Param("status") String status);
    /** 按归一化标题关联上一版本，标记延续事项。 */
    int reconcile(@Param("id") long id, @Param("previous") long previous);
    /** 上一稿手动分派的快照及旧数据的调整依据。 */
    record HandlerCarrySource(long sourceFindingId, String handlerOverride, String legacyAutomatic, String legacySelected) {}

    /** 根据上一稿版本 previous 批量读取有效事项的人工分派依据，返回按来源事项标识的记录。 */
    List<HandlerCarrySource> handlerCarrySources(@Param("previous") long previous);

    /** 首次写入分派快照时，兼容曾在同一责任部门多次手调的历史事项。 */
    String legacyAutomaticHandlers(@Param("id") long findingId);

    /** 保存该事项人工调整后的经办人覆盖。 */
    void saveHandlerOverride(@Param("id") long findingId, @Param("state") String state);
    /** 复制来源反馈，按传入布局保存旧栏位和新增栏位。 */
    int carryFeedback(@Param("id") long findingId, @Param("source") long feedbackId, @Param("layout") String layout);
    /**
     * 为同组同顺序的目标批量复制合并快照，保留首条来源的行级提交信息。
     * @param ids 已验证的目标事项
     * @param source 来源反馈行
     * @param judgement 汇总判断
     * @param explanation 含截图索引的完整说明
     * @param layout 有序条目及来源修订
     * @return 写入的目标数
     */
    int insertMergedFeedback(@Param("ids") List<Long> ids, @Param("source") long source,
            @Param("judgement") String judgement, @Param("explanation") String explanation, @Param("layout") String layout);

    /** 将 users 中的经办人标为已完成，ids 为同组目标事项，返回更新的分派行数。 */
    int completeMergedHandlers(@Param("ids") List<Long> ids, @Param("users") Set<String> users);

    /** 按共同判断设置已全员完成的事项状态，ids 为目标事项，status 为最终状态，返回更新数。 */
    int completeMergedFindings(@Param("ids") List<Long> ids, @Param("status") String status);

    /** 统计指定类别及筛选条件下的配置数量。 */
    List<Entry> scopedConfigs(@Param("kind") String kind, @Param("typeId") long typeId);
    /** 在材料类型作用域内新增配置项。 */
    int createScopedConfig(@Param("kind") String kind, @Param("entry") Entry entry, @Param("typeId") long typeId);
    record ScopedDepartmentSettings(String materialType, String department, String supervisorIds,
                                    boolean customRules, String ignoreRules, boolean keywordHandlers,
                                    String feedbackUrl, boolean supervisorNotification) {}

    /** 读取各材料类型与部门组合的独立配置。 */
    List<ScopedDepartmentSettings> scopedDepartmentSettings(@Param("typeId") Long typeId);
    /** 按版本对应的材料类型读取该部门的组织督办人。 */
    String scopedSupervisorIds(@Param("versionId") long versionId, @Param("department") String department);
    /** 保存部门的督办人、忽略规则和可选反馈地址。 */
    int saveScopedDepartmentSettings(@Param("typeId") long typeId, @Param("settings") ScopedDepartmentSettings settings,
    /** 删除指定材料类型与部门的独立配置。 */
                                     @Param("updateFeedbackUrl") boolean updateFeedbackUrl);
    /**
     * 单独更新催办通知开关，保留该部门的督办人及其他配置。
     * @param typeId 材料类型 ID
     * @param department 部门名称
     * @param enabled 是否允许发送逾期催复邮件
     * @return 更新的配置行数
     */
    int switchSupervisorNotification(@Param("typeId") long typeId, @Param("department") String department,
                                     @Param("enabled") boolean enabled);

    int deleteScopedDepartmentSettings(@Param("typeId") long typeId, @Param("department") String department);
    /** 更新指定材料类型与部门的关键字经办人开关。 */
    int switchScopedDepartmentKeywordHandlers(@Param("typeId") long typeId, @Param("department") String department,
    /** 检查材料类型是否仍有关联的部门配置。 */
                                             @Param("enabled") boolean enabled);
    boolean hasScopedMaterialSettings(@Param("id") long id);
    /** 检查是否仍存在尚未分类的历史批次。 */
    boolean hasUntypedMaterialBatches();
    /** 读取指定版本所属材料类型的配置 ID。 */
    Long versionMaterialTypeId(@Param("id") long versionId);

    /** 统计当前筛选条件下的配置记录。 */
    long filteredConfigCount(@Param("kind") String kind, @Param("keyword") String keyword,
                             @Param("target") String target, @Param("materialType") String materialType);

    /** 按类别、筛选条件和分页参数读取配置。 */
    List<Entry> filteredConfigs(@Param("kind") String kind, @Param("keyword") String keyword,
                               @Param("target") String target, @Param("materialType") String materialType,
                               @Param("size") int size, @Param("offset") long offset);

    /** 统计指定类别及筛选条件下的配置数量。 */
    long configCount(@Param("kind") String kind, @Param("keyword") String keyword, @Param("target") String target);
    /** 按类别、名称和目标值分页查询材料类型、部门关键字及标题板块相关配置。 */
    List<Entry> configs(@Param("kind") String kind, @Param("keyword") String keyword, @Param("target") String target, @Param("size") int size, @Param("offset") long offset);
    /** 查询可选择的正式板块名称。 */
    List<String> sections(@Param("typeId") long typeId);
    /** 删除指定类别下匹配主键的单条配置。 */
    int deleteConfig(@Param("kind") String kind, @Param("id") long id);

    /** 在写入事务中锁定部门关键字并返回其原归属部门，供更新和删除校验。 */
    String lockDepartmentKeywordTarget(@Param("id") long id);

    /** 新增材料类型、部门关键字、标题或板块相关配置。 */
    int createConfig(@Param("kind") String kind, @Param("entry") Entry entry);
    /** 更新指定类别的配置内容及编辑时间。 */
    int updateConfig(@Param("kind") String kind, @Param("entry") Entry entry);
    /** 查询材料批次下的历史明细链接配置。 */
    List<Map<String,Object>> links(@Param("id") long id);
    /** 为材料批次保存一条明细跳转链接。 */
    int createLink(@Param("id") long id, @Param("body") Map<String,Object> body, @Param("user") String user);
    /** 读取指定版本的部门邮件预览标题。 */
    String mailSubject(@Param("id") long id);
    /** 查询指定部门对应的事项，供历史邮件预览使用。 */
    List<Map<String,Object>> mailFindings(@Param("id") long id, @Param("department") String department);
    /** 登记部门邮件发送记录及操作用户。 */
    int recordMail(@Param("id") long id, @Param("department") String department, @Param("preview") Map<String,Object> preview, @Param("user") String user);
}
