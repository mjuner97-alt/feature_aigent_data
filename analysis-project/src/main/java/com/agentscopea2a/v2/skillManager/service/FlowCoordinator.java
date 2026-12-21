package com.agentscopea2a.v2.skillManager.service;

import static com.agentscopea2a.v2.config.AiChatRuntimeConfigKeys.LONG_TASK_NODE_CACHE_ENABLED;

import com.agentscopea2a.v2.hooks.ScriptExecOutputExtractor;
import com.agentscopea2a.v2.runner.HarnessA2aRunnerV2;
import com.agentscopea2a.v2.service.ChatRuntimeConfigService;
import com.agentscopea2a.v2.skillManager.config.SkillFlowProperties;
import com.agentscopea2a.v2.skillManager.entity.*;
import com.agentscopea2a.v2.skillManager.flowcache.FlowNodeCacheService;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import com.agentscopea2a.v2.tools.ToolResultRegistry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import jakarta.annotation.PreDestroy;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Skill Flow 执行协调器(后台工作线程的心脏):
 * <ol>
 *   <li>{@link #scan} 定时扫描可运行节点(QUEUED/RETRY_WAIT/租约过期),经
 *       {@link FlowNodeClaimService} 抢占认领后提交到工作线程池;同一周期内先兜底补建
 *       指标就绪但推送触发丢失的每日自动执行;</li>
 *   <li>{@link #executeNode} 渲染节点问题模板 -> 调 AI 执行该节点 skill,成功后推进;</li>
 *   <li>{@link #advance} 推进:放行等待节点、处理取消、全部终态后触发汇总与通知;</li>
 *   <li>{@link #expirePreviousDays} 跨天兜底:仍在等指标(WAITING_METRICS)的执行直接判失败。</li>
 * </ol>
 * 所有长任务共享 workerPermits 执行名额，名额数量统一由 SkillFlowProperties.WORKER_COUNT 控制。
 */
@Component
@ConditionalOnProperty(prefix = "harness.a2a.skill-flow", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FlowCoordinator {

    private static final Logger log = LoggerFactory.getLogger(FlowCoordinator.class);

    @org.springframework.beans.factory.annotation.Autowired
    private TeamReportService teamReports;

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    private final SkillFlowMapper mapper;
    private final HarnessA2aRunnerV2 runner;
    private final ObjectMapper json;
    private final Clock clock;
    private final FlowTemplateEngine templates = new FlowTemplateEngine();
    /** 本实例的工作者标识,写入租约字段,多实例部署时用于区分谁认领了节点。 */
    private final String workerId = UUID.randomUUID().toString();
    /** Stable address of this backend instance, recorded on every node attempt. */
    private final String executionIp = resolveExecutionIp();
    /** 固定大小工作线程池:同一时刻最多 workerCount 个节点在执行。 */
    private final ExecutorService workers;
    /**
     * 执行超时后的恢复线程池。
     *
     * <p>租约是单次节点执行的超时保护，不是续租机制：模型调用超过租约后，
     * 原尝试视为失效，恢复尝试必须能绕过仍被旧调用占用的普通 worker 立即启动。
     */
    private final ExecutorService recoveryWorkers;
    /** 工作容量信号量:池子满时 scan 不再认领新节点,避免认领后无处执行。 */
    private final Semaphore workerPermits;
    // 提交回调串行扫描，批量入队时最多再排一次，避免每个事件占用一个数据库连接。
    private final AtomicBoolean dispatchPending = new AtomicBoolean();
    private final ExecutorService dispatchWorker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "skill-flow-dispatch");
        thread.setDaemon(true);
        return thread;
    });
    private final FlowCompletionService completionService;
    private final FlowNodeClaimService claimService;
    private final NodeAttemptCompletionService attemptCompletionService;
    private final ToolResultRegistry toolResultRegistry;
    /** Python 节点直接执行注册脚本用(与脚本调试运行同一链路,含 params_schema 校验)。 */
    private final com.agentscopea2a.v2.tools.ScriptExecTool scriptExecTool;
    /** 脚本参数取值规则解析:scriptParamsJson 里的 {"$dynamic": config} 执行时解析成真实值。 */
    private final ScriptParamRuleService paramRuleService;
    /** 流程执行生命周期服务:scan 周期里兜底补建"指标已就绪但未被推送触发"的每日自动执行。 */
    private final FlowExecutionService flowExecutionService;
    /** 节点结果缓存:同流程同节点同问题同数据日期的长任务结果复用(缓存异常自动降级为 miss)。 */
    private final FlowNodeCacheService nodeCache;
    private final LongTaskNodeExecutionLogService nodeLogService;
    private final ChatRuntimeConfigService runtimeConfigService;

    @org.springframework.beans.factory.annotation.Autowired
    private FlowSchedulerGuard schedulerGuard;

    /** 要求绕过缓存重新执行的节点执行 ID(手动重跑单个节点时置入,执行时取出)。 */
    private final Set<Long> refreshRequested = ConcurrentHashMap.newKeySet();

    private record RunningCall(Long executionId, Thread thread) {}

    private static final class FlowCancelledException extends RuntimeException {}

    private final Map<RunningCall, Boolean> runningCalls = new ConcurrentHashMap<>();

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onFlowCancelled(FlowCancelledEvent event) {
        runningCalls.keySet().stream()
            .filter(call -> event.executionId().equals(call.executionId()))
            .forEach(this::interruptCall);
    }

    /** 多实例部署时，由持有节点的实例检查已提交的终止状态。 */
    @Scheduled(fixedDelay = 1000)
    public void interruptCancelledCalls() {
        var callsByExecution = runningCalls.keySet().stream()
            .collect(java.util.stream.Collectors.groupingBy(RunningCall::executionId));
        for (var entry : callsByExecution.entrySet()) {
            SkillFlowExecution execution = mapper.selectFlowExecutionById(entry.getKey());
            if (execution != null && execution.getStatus() == FlowExecutionStatus.CANCELLED) {
                entry.getValue().forEach(this::interruptCall);
            }
        }
    }

    private void interruptCall(RunningCall call) {
        runningCalls.computeIfPresent(call, (key, interrupted) -> {
            if (!interrupted) key.thread().interrupt();
            return true;
        });
    }

    private <T> T runCancellable(Long executionId, java.util.function.Supplier<T> operation) {
        RunningCall call = new RunningCall(executionId, Thread.currentThread());
        runningCalls.put(call, false);
        try {
            SkillFlowExecution execution = mapper.selectFlowExecutionById(executionId);
            if (execution == null || execution.getStatus() == FlowExecutionStatus.CANCELLED ||
                execution.getStatus() == FlowExecutionStatus.CANCEL_REQUESTED) {
                throw new FlowCancelledException();
            }
            if (Boolean.TRUE.equals(runningCalls.get(call))) throw new FlowCancelledException();
            return operation.get();
        } finally {
            if (Boolean.TRUE.equals(runningCalls.remove(call))) {
                Thread.interrupted();
                throw new FlowCancelledException();
            }
        }
    }

    public FlowCoordinator(
        SkillFlowMapper mapper,
        HarnessA2aRunnerV2 runner,
        ObjectMapper json,
        Clock skillFlowClock,
        FlowCompletionService completionService,
        FlowNodeClaimService claimService,
        NodeAttemptCompletionService attemptCompletionService,
        ToolResultRegistry toolResultRegistry,
        FlowNodeCacheService nodeCache,
        FlowExecutionService flowExecutionService,
        com.agentscopea2a.v2.tools.ScriptExecTool scriptExecTool,
        ScriptParamRuleService paramRuleService,
        LongTaskNodeExecutionLogService nodeLogService,
        ChatRuntimeConfigService runtimeConfigService
    ) {
        this.mapper = mapper;
        this.runner = runner;
        this.json = json;
        this.clock = skillFlowClock;
        this.completionService = completionService;
        this.claimService = claimService;
        this.attemptCompletionService = attemptCompletionService;
        this.toolResultRegistry = toolResultRegistry;
        this.nodeCache = nodeCache;
        this.flowExecutionService = flowExecutionService;
        this.scriptExecTool = scriptExecTool;
        this.paramRuleService = paramRuleService;
        this.nodeLogService = nodeLogService;
        this.runtimeConfigService = runtimeConfigService;
        log.info("Long-task execution host IP: {}", executionIp);
        int workerCount = Math.max(1, SkillFlowProperties.WORKER_COUNT);
        this.workerPermits = new Semaphore(workerCount);
        this.workers = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "skill-flow-worker");
            t.setDaemon(true);
            return t;
        });
        this.recoveryWorkers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "skill-flow-recovery-worker");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 启动时回收可重试的遗留节点。团队报告保留仍有效的租约，以免接管其他实例的执行。
     */
    @jakarta.annotation.PostConstruct
    void recoverNodesAfterRestart() {
        int recovered = mapper.recoverAbandonedRunningNodes(
            workerId,
            LocalDateTime.now(clock),
            schedulerGuard.isAllowed()
        );
        if (recovered > 0) {
            log.warn("Recovered {} abandoned long-task nodes after worker restart", recovered);
        }
    }

    /**
     * 定期收尾跨天等待、失联和取消中的执行，再派发可运行节点。
     * 租约恢复和重试按触发类型检查自动调度开关，因此手动报告也能在关闭自动调度时继续推进。
     * 最后补建推送触发丢失的自动执行，入队事件会在事务提交后触发派发。
     */
    @Scheduled(fixedDelay = SkillFlowProperties.SCAN_INTERVAL_MS)
    public void scan() {
        log.info("FlowCoordinator.scan tick: workerId={}, schedulerAllowed={}", workerId, schedulerGuard.isAllowed());
        // 统一取当前时间:租约过期判断、跨天判断都用同一个时刻,避免一轮扫描内时钟漂移
        LocalDateTime now = LocalDateTime.now(clock);
        expirePreviousDays(); // 跨天兜底:仍在等指标(WAITING_METRICS)的执行直接判失败
        expireExhaustedNodes(now);
        for (var cancelled : mapper.selectCancellingObjectExecutions()) advance(cancelled.getId());
        dispatchRunnableNodes(); // 认领并调度可运行节点

        flowExecutionService.scanAutoTriggerFlows();
    }

    /**
     * 最终超时兜底：节点已经达到最大尝试次数，且最后一次执行租约也已到期，
     * 说明工作者死亡或模型调用长期无响应。此时不再重试，直接标记节点失败并推进流程，
     * 避免节点和流程永久显示“执行中”。尚未达到最大次数的过期节点由普通扫描逻辑重新认领重试。
     */
    private void expireExhaustedNodes(LocalDateTime now) {
        for (SkillFlowNodeExecution node : mapper.selectExpiredExhaustedNodes(now, schedulerGuard.isAllowed())) {
            try {
                if (attemptCompletionService.expireExhausted(node, now)) advance(node.getFlowExecutionId());
            } catch (RuntimeException e) {
                // 单个流程收尾失败不能阻断其余超时节点和本轮重试扫描。
                log.error("Long task expiry failed: nodeId={}, flowExecutionId={}", node.getId(), node.getFlowExecutionId(), e);
            }
        }
    }

    /** 流程提交后在独立线程派发，避免认领事务复用已提交但尚未解绑的数据库连接。 */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onFlowQueued(FlowQueuedEvent event) {
        log.info("Long task dispatch requested: executionId={}", event.flowExecutionId());
        dispatchAsync();
    }

    /** 合并同时提交的唤醒请求，扫描开始后新到的请求仍可触发下一轮。 */
    private void dispatchAsync() {
        if (!dispatchPending.compareAndSet(false, true)) return;
        try {
            dispatchWorker.execute(() -> {
                dispatchPending.set(false);
                try {
                    dispatchRunnableNodes();
                } catch (RuntimeException e) {
                    log.error("Long task dispatch failed, will retry on scheduled scan", e);
                }
            });
        } catch (RejectedExecutionException e) {
            dispatchPending.set(false);
            log.warn("Long task dispatch rejected during shutdown", e);
        }
    }

    /** 重跑期间先提交节点重置操作，再让工作线程认领，避免读到上次尝试的状态。 */
    private void dispatchAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            dispatchRunnableNodes();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /** 仅在提交成功时派发，回滚时保留原节点状态。 */
            @Override
            public void afterCommit() {
                dispatchAsync();
            }
        });
    }

    private void dispatchRunnableNodes() {
        LocalDateTime now = LocalDateTime.now(clock);
        // 候选集 = QUEUED / 到重试时间的 RETRY_WAIT / 租约过期的 RUNNING(可恢复重试),
        // 并检查 next_run_at(退避时间)、租约有效期和报告对象执行顺序。
        // 候选只是"有资格跑",还必须 claim 原子抢占成功才真正执行。
        // selectRunnableNodes SQL 逻辑(mybatis/mapper/gauss/SkillFlowMapper.xml)：
        // 1) 状态候选：QUEUED / RETRY_WAIT；或「RUNNING 但租约已过期且 attempt_count < max_attempts」
        //    （原执行超时/失联，尝试次数未用尽仍可重试恢复）；
        // 2) 退避到期：next_run_at 为 NULL 或 <= now（失败重试的退避间隔未到不捞）；
        // 3) 租约空闲：lease_expires_at 为 NULL 或 <= now（不捞走仍被其他 worker 持租执行中的节点）；
        // 4) 按类型优先级及执行顺序 LIMIT 100，防止单轮扫描刷库。
        // 注意：返回的只是「有资格跑」的候选，还须经 claimService.claim 原子抢占
        // （条件 UPDATE 切 RUNNING + 写租约，谁先执行谁赢）成功才真正提交执行，
        // 多实例部署时由此保证同一节点只被一个 worker 执行。safeNodes 仅过滤 null 元素做防御。
        List<SkillFlowNodeExecution> runnable = safeNodes(mapper.selectRunnableNodes(now, schedulerGuard.isAllowed()));
        if (!runnable.isEmpty()) {
            log.info(
                "Skill flow dispatch scan found {} runnable node(s): {}",
                runnable.size(),
                runnable.stream().map(SkillFlowNodeExecution::getId).toList()
            );
        }
        for (SkillFlowNodeExecution node : runnable) {
            // RUNNING 且租约已过期 = 原执行超时/失联;这类恢复尝试走独立线程池,不占普通池许可
            boolean expiredAttempt =
                node.getStatus() == FlowNodeExecutionStatus.RUNNING &&
                (node.getLeaseExpiresAt() == null || !node.getLeaseExpiresAt().isAfter(now));
            // 普通池满时继续检查本批候选，后面的失联节点仍可由恢复线程池接管。
            if (!expiredAttempt && !workerPermits.tryAcquire()) continue;
            // 原子抢占:把节点标记为本 worker 认领并写入新租约;失败说明被其他实例/线程抢先,让出许可
            boolean claimed;
            try {
                claimed = claimService.claim(node.getId(), workerId, now.plusSeconds(SkillFlowProperties.LEASE_SECONDS), now);
            } catch (RuntimeException e) {
                // 数据库异常时没有工作线程接手释放许可，不能让一次认领失败耗尽后续调度容量。
                if (!expiredAttempt) workerPermits.release();
                log.error("Long task claim failed: nodeId={}, flowExecutionId={}", node.getId(), node.getFlowExecutionId(), e);
                continue;
            }
            if (claimed) {
                // claimNode increments attempt_count in the database. Keep the
                // object passed to the worker in sync before the parameter
                // snapshot is frozen; otherwise freezeNodeScriptParams uses
                // the old attempt number and rejects the update, leaving the
                // node stuck in RUNNING.
                node.setAttemptCount((node.getAttemptCount() == null ? 0 : node.getAttemptCount()) + 1);
                node.setLeaseOwner(workerId);
                node.setLeaseExpiresAt(now.plusSeconds(SkillFlowProperties.LEASE_SECONDS));
                log.info(
                    "Long task node claimed: nodeId={}, flowExecutionId={}, workerId={}",
                    node.getId(),
                    node.getFlowExecutionId(),
                    workerId
                );
                try {
                    // 失联恢复走 recoveryWorkers(弹性线程池,与普通池隔离),
                    // 否则旧调用占着普通池 worker,恢复任务永远排不上队
                    ExecutorService executor = expiredAttempt ? recoveryWorkers : workers;
                    log.info(
                        "Long task node dispatching: nodeId={}, flowExecutionId={}, workerId={}, executor={}",
                        node.getId(),
                        node.getFlowExecutionId(),
                        workerId,
                        expiredAttempt ? "recovery" : "normal"
                    );
                    executor.submit(() -> {
                        try {
                            log.info(
                                "Long task node worker started: nodeId={}, flowExecutionId={}, workerId={}",
                                node.getId(),
                                node.getFlowExecutionId(),
                                workerId
                            );
                            executeNode(node.getId());
                        } catch (Throwable e) {
                            // executeNode 内部已兜底,这里防御未被捕获的异常逃逸,至少留下日志
                            log.error("Skill flow node {} worker task crashed", node.getId(), e);
                        } finally {
                            // 恢复任务没有占用普通池许可，因此这里不能释放普通许可。
                            if (!expiredAttempt) workerPermits.release();
                        }
                    });
                } catch (RejectedExecutionException e) {
                    if (!expiredAttempt) workerPermits.release();
                    throw e;
                }
            } else {
                log.warn(
                    "Long task node claim rejected: nodeId={}, flowExecutionId={}, status={}",
                    node.getId(),
                    node.getFlowExecutionId(),
                    node.getStatus()
                );
                if (!expiredAttempt) workerPermits.release(); // 认领失败时让出执行名额
            }
        }
    }

    /** 执行单个节点:渲染模板 -> 调 skill -> 写结果并推进;失败按可重试分类决定重试或终止。 */
    private void executeNode(Long nodeId) {
        log.info("Long task node execution entered: nodeId={}, workerId={}", nodeId, workerId);
        // 整个方法都包在 try/catch 内:开审计记录前的任何异常(数据库抖动、唯一键冲突等)
        // 也会走失败收尾并留日志,而不是把已认领的节点静默卡成无人处理的 RUNNING 僵尸。
        SkillFlowNodeExecution node = null;
        SkillFlowExecution flow = null;
        SkillFlowNodeAttempt audit = null;
        LocalDateTime started = LocalDateTime.now(clock);
        int attempt = 0;
        String attemptLeaseOwner = null;
        String requestId = null;
        Map<String, Object> scriptParams = null;
        String result = null;
        FlowNodeCacheService.Claim cacheClaim = null;
        String stage = "LOAD_EXECUTION";
        try {
            if (nodeId == null) throw new IllegalArgumentException("NodeExecutionIdMissing");
            node = mapper.selectNodeExecution(nodeId);
            if (node == null) return;
            Long flowExecutionId = Objects.requireNonNull(node.getFlowExecutionId(), "FlowExecutionIdMissing");
            flow = mapper.selectFlowExecutionById(flowExecutionId);
            // 流程已请求取消/已取消:节点直接置 CANCELLED
            if (
                flow == null ||
                flow.getStatus() == FlowExecutionStatus.CANCEL_REQUESTED ||
                flow.getStatus() == FlowExecutionStatus.CANCELLED
            ) {
                cancel(node, flow);
                return;
            }
            Objects.requireNonNull(flow.getStatus(), "FlowStatusMissing");
            Objects.requireNonNull(node.getStatus(), "NodeStatusMissing");
            started = LocalDateTime.now(clock);
            stage = "PREPARE_ATTEMPT";
            // 历史数据可能没有 attempt_count；避免 Integer 自动拆箱触发 NPE。
            // claimNode has already incremented the persisted attempt count;
            // protect completion updates from stale mapper snapshots that
            // still expose zero.
            attempt = Math.max(1, node.getAttemptCount() == null ? 0 : node.getAttemptCount());
            attemptLeaseOwner = node.getLeaseOwner();
            // 认领成功但可能有上次遗留的 RUNNING 尝试记录,先作废再开新尝试
            mapper.failRunningAttemptsForNode(nodeId, started);
            // 手动重跑会把 attempt_count 归零重新获得重试预算,而审计表对 (节点, 尝试号) 有唯一索引;
            // 尝试号必须避开历史记录,否则唯一键冲突会在 try 之前抛出,节点永远停留在 RUNNING。
            int attemptNo = Math.max(attempt, mapper.selectMaxAttemptNo(nodeId) + 1);
            audit = SkillFlowNodeAttempt.builder()
                .nodeExecutionId(nodeId)
                .attemptNo(attemptNo)
                .executionIp(executionIp)
                .status(FlowNodeAttemptStatus.RUNNING)
                .retryable(false)
                .startedAt(started)
                .build();
            mapper.insertAttempt(audit);
            stage = "BUILD_PROMPT";
            boolean scriptNode = node.getScriptId() != null && !node.getScriptId().isBlank();
            String template = node.getQuestionTemplateSnapshot();
            // Python 节点问题模板选填:空模板用"执行脚本 <scriptId>"做审计展示;Skill 节点沿用原始问题兜底
            String rendered =
                template == null || template.isBlank()
                    ? scriptNode
                        ? "执行脚本 " + node.getScriptId()
                        : Objects.toString(flow.getOriginalQuestion(), "")
                    : templates.render(
                          template,
                          new FlowTemplateEngine.Context(
                              FlowTemplateEngine.withPublic(
                                  flow,
                                  Map.of(
                                      // Map.of rejects null values; old flow snapshots may omit optional fields.
                                      "server_date",
                                      Objects.toString(flow.getDataDate(), LocalDate.now(clock).toString()),
                                      "original_question",
                                      Objects.toString(flow.getOriginalQuestion(), ""),
                                      "flow_name",
                                      Objects.toString(flow.getFlowName(), ""),
                                      "skill_name",
                                      Objects.toString(node.getSkillName(), "")
                                  )
                              )
                          )
                      );
            String question = scriptNode ? rendered : buildPrompt(node, rendered);
            node.setRenderedQuestion(question);
            // Python 节点参数规则解析:scriptParamsJson 里的 {"$dynamic": config} 按数据日期解析成真实值
            // (版本/季度/年份类参数随时间自动更新, 不用每次发版改流程定义)。
            // 解析后的参数参与缓存 key: 改参数后旧缓存自然 miss, 不会命中旧参数的结果。
            if (scriptNode) {
                stage = "RESOLVE_SCRIPT_PARAMS";
                LocalDate anchor = flow.getDataDate() == null ? LocalDate.now(clock) : flow.getDataDate();
                scriptParams = ScriptExecutionParamsSnapshot.resolve(mapper, paramRuleService, json, node, anchor);
            }
            stage = "NODE_CACHE_LOOKUP";
            // 默认关闭:不走 hit/claim,不再往 node_cache 表写数据;需要时再显式打开
            boolean cacheEnabled = runtimeConfigService
                .resolve(flow.getTriggerUserId(), "")
                .getBooleanOrDefault(LONG_TASK_NODE_CACHE_ENABLED, false);
            // 节点结果缓存:缓存 key 维度 = 节点(流程+nodeKey+脚本/Skill) + 版本(脚本 id / skillId) + 渲染后问题(输入) + 数据日期。
            // 手动重跑单个节点会置入 refreshRequested,要求绕过缓存重新执行。
            String cacheNodeId = scriptNode
                ? "flow-" + flow.getFlowId() + "-" + node.getNodeKey() + "-script-" + node.getScriptId()
                : "flow-" + flow.getFlowId() + "-" + node.getNodeKey() + "-skill-" + node.getSkillId();
            if (flow.getBatchId() != null) cacheNodeId += "-object-" + flow.getTeamId();
            String cacheVersion = scriptNode
                ? ScriptParameterCacheVersion.build(node.getScriptId(), node.getScriptParamsJson(), json)
                : String.valueOf(node.getSkillId());
            boolean forceRefresh = refreshRequested.remove(nodeId) ||
                (scriptNode && Boolean.TRUE.equals(flow.getScriptRerun())) ||
                (flow.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC && attempt == 1 && attemptNo > 1);
            result = cacheEnabled
                ? nodeCache
                      .hit(cacheNodeId, cacheVersion, question, scriptParams, flow.getDataDate(), forceRefresh)
                      .orElse(null)
                : null;
            boolean cacheHit = result != null;
            if (!cacheHit) {
                if (cacheEnabled) {
                    cacheClaim = nodeCache.claim(
                        cacheNodeId,
                        cacheVersion,
                        question,
                        scriptParams,
                        flow.getDataDate(),
                        forceRefresh
                    );
                }
                if (scriptNode) {
                    // Python 脚本节点:不走 AI,按脚本注册直接执行,参数已解析(含动态时间参数值)
                    stage = "RUN_SCRIPT";
                    SkillFlowNodeExecution scriptExecution = node;
                    Map<String, Object> parameters = scriptParams;
                    result = runCancellable(flow.getId(), () -> runScriptDirect(scriptExecution, parameters));
                    validateNodeResult(result, true);
                    // 只有抢占成功的执行才把结果写回缓存;输家照常返回结果但不落库、不覆盖赢家文件。
                    if (cacheClaim != null && cacheClaim.won()) nodeCache.success(cacheClaim, result);
                } else {
                    stage = "CREATE_RUNTIME_CONTEXT";
                    String triggerUserId = requireText(flow.getTriggerUserId(), "TriggerUserIdMissing");
                    RuntimeContext context = RuntimeContext.builder()
                        .sessionId("flow-" + flow.getId() + "-" + node.getNodeKey())
                        .userId(triggerUserId)
                        .build();
                    requestId = java.util.UUID.randomUUID().toString();
                    context.put(com.agentscopea2a.v2.hooks.ChatScriptExecResultHook.ENABLED_CTX_KEY, Boolean.TRUE);
                    context.put(com.agentscopea2a.v2.hooks.ChatScriptExecResultHook.REQUEST_ID_CTX_KEY, requestId);
                    stage = "RUN_SKILL";
                    String nodeQuestion = question;
                    List<AgentEvent> events = runCancellable(flow.getId(), () -> runner
                        .streamEvents(
                            List.of(
                                Msg.builder()
                                    .role(MsgRole.USER)
                                    .content(TextBlock.builder().text(nodeQuestion).build())
                                    .build()
                            ),
                            context
                        )
                        .collectList()
                        .block(Duration.ofMinutes(SkillFlowProperties.NODE_EXECUTION_TIMEOUT_MINUTES)));
                    stage = "EXTRACT_RESULT";
                    result = toolResultRegistry.resolveAndAppendCurrentResults(
                        extract(events),
                        toolResultRegistry.getRequestRefs(requestId)
                    );
                    validateNodeResult(result, false);
                    // 只有抢占成功的执行才把结果写回缓存;输家照常返回结果但不落库、不覆盖赢家文件。
                    if (cacheClaim != null && cacheClaim.won()) nodeCache.success(cacheClaim, result);
                }
            } else {
                log.info("Skill flow node {} served from node cache", nodeId);
            }
            // 软取消检查点:节点已跑完但结果尚未落库,此时流程已请求取消则丢弃结果——
            // 节点置 CANCELLED 并触发 advance 善后(后续节点不再执行,流程落终态 CANCELLED)。
            flow = mapper.selectFlowExecutionById(flow.getId());
            if (
                flow.getStatus() == FlowExecutionStatus.CANCEL_REQUESTED ||
                flow.getStatus() == FlowExecutionStatus.CANCELLED
            ) {
                completeAudit(
                    audit,
                    FlowNodeAttemptStatus.CANCELLED,
                    false,
                    "CANCELLED",
                    "Flow cancelled before result persisted",
                    started
                );
                nodeLogService.record(
                    flow,
                    node,
                    audit,
                    json(scriptParams == null ? Map.of() : scriptParams),
                    result,
                    "Flow cancelled before result persisted"
                );
                cancel(node, flow);
                return;
            }
            String resultJson = json(Map.of("text", result));
            stage = "PERSIST_RESULT";
            if (
                attemptCompletionService.completeSuccess(
                    node,
                    attempt,
                    attemptLeaseOwner,
                    resultJson,
                    LocalDateTime.now(clock),
                    audit
                )
            ) {
                stage = "ADVANCE_FLOW";
                // 节点已经提交，流程推进和日志异常不能再把本次尝试当作执行失败处理。
                try {
                    advance(flow.getId());
                } catch (RuntimeException advanceError) {
                    log.error("Failed to advance completed node: flowId={}, nodeId={}", flowExecutionId, nodeId, advanceError);
                }
                try {
                    nodeLogService.record(flow, node, audit, json(scriptParams == null ? Map.of() : scriptParams),
                            audit.getStatus() == FlowNodeAttemptStatus.SUCCESS ? result : null, null);
                } catch (RuntimeException logError) {
                    log.error("Failed to log completed node: nodeId={}", nodeId, logError);
                }
            } else {
                log.info("Ignoring stale success for node {} attempt {}", nodeId, attempt);
            }
        } catch (Exception error) {
            // 长任务失败:回收自己抢占的缓存锁,避免留下 10 分钟的僵尸 BUILDING 挡住后续重跑。
            if (cacheClaim != null) {
                try {
                    nodeCache.failure(cacheClaim);
                } catch (Exception cacheCleanupError) {
                    log.warn("Failed to release node cache claim: nodeId={}", nodeId, cacheCleanupError);
                }
            }
            if (error instanceof FlowCancelledException) {
                if (audit != null) completeAudit(audit, FlowNodeAttemptStatus.CANCELLED, false, "CANCELLED", "Flow cancelled", started);
                if (node != null && flow != null) nodeLogService.record(
                    flow, node, audit, json(scriptParams == null ? Map.of() : scriptParams), result, "Flow cancelled"
                );
                return;
            }
            Long flowId = flow != null ? flow.getId() : node != null ? node.getFlowExecutionId() : null;
            FlowFailureDiagnostic diagnostic = FlowFailureDiagnostic.capture(error, stage, flowId, node);
            log.error(
                "Skill flow node execution failed: errorId={}, stage={}, nodeId={}, flowId={}, attempt={}",
                diagnostic.errorId(),
                diagnostic.stage(),
                nodeId,
                flowId,
                attempt,
                error
            );
            // 可重试错误(超时/429/5xx 等)且未到最大尝试次数 -> RETRY_WAIT,指数退避(1s/2s/4s/8s)
            // 老数据可能没有最大重试次数；按单次执行处理，不能让错误处理本身再次抛 NPE，
            // 否则节点会永远停留在 RUNNING，流程也无法进入最终状态。
            int maxAttempts = node == null || node.getMaxAttempts() == null ? 1 : Math.max(1, node.getMaxAttempts());
            boolean retryable = retryable(error) && attempt < maxAttempts;
            String errorCode = retryable ? "RETRYABLE_ERROR" : "EXECUTION_FAILED";
            String errorMessage = diagnostic.displayMessage();
            if (retryable && node != null) {
                node.setNextRunAt(LocalDateTime.now(clock).plusSeconds(1L << Math.min(attempt, 3)));
            }
            if (audit != null) {
                try {
                    completeAudit(audit, FlowNodeAttemptStatus.FAILED, retryable, errorCode, errorMessage, started);
                    nodeLogService.record(
                        flow,
                        node,
                        audit,
                        json(scriptParams == null ? Map.of() : scriptParams),
                        result,
                        errorMessage
                    );
                } catch (Exception auditError) {
                    // 错误收尾也可能遇到数据库异常；记录二次故障，但继续尝试回写节点终态。
                    log.error(
                        "Failed to persist skill flow attempt failure: nodeId={}, attempt={}",
                        nodeId,
                        attempt,
                        auditError
                    );
                }
            } else {
                log.warn("Skill flow node {} failed before attempt record was created", nodeId);
            }
            if (node != null && flow != null) {
                try {
                    boolean completed = attemptCompletionService.completeFailure(
                        node,
                        attempt,
                        attemptLeaseOwner,
                        retryable,
                        errorCode,
                        errorMessage,
                        LocalDateTime.now(clock)
                    );
                    if (completed && (!retryable || node.getStatus() == FlowNodeExecutionStatus.CANCELLED)) {
                        advance(flow.getId());
                    } else if (!completed) {
                        log.info("Ignoring stale failure for node {} attempt {}", nodeId, attempt);
                    }
                } catch (Exception persistenceError) {
                    log.error(
                        "Failed to persist skill flow node failure: nodeId={}, flowId={}, attempt={}",
                        nodeId,
                        flow.getId(),
                        attempt,
                        persistenceError
                    );
                }
            } else {
                log.error(
                    "Skill flow node {} failure could not be persisted (node/flow unavailable): {}",
                    nodeId,
                    errorMessage
                );
            }
        } finally {
            if (requestId != null) {
                try {
                    toolResultRegistry.clearRequestRefs(requestId);
                } catch (Exception cleanupError) {
                    log.error(
                        "Failed to clear tool result references: nodeId={}, requestId={}",
                        nodeId,
                        requestId,
                        cleanupError
                    );
                }
            }
        }
    }

    /** 推进流程状态:取消善后、放行等待节点、全部终态后汇总收尾。 */
    private void advance(Long flowId) {
        SkillFlowExecution flow = mapper.selectFlowExecutionById(flowId);
        if (flow == null) return;
        FlowExecutionStatus flowStatus = Objects.requireNonNull(flow.getStatus(), "FlowStatusMissing");
        List<SkillFlowNodeExecution> nodes = safeNodes(mapper.selectNodeExecutions(flow.getId()));
        if (nodes.isEmpty()) throw new IllegalStateException("FlowNodesMissing");
        // 取消中:所有未终态节点置 CANCELLED,流程落终态 CANCELLED
        if (flowStatus == FlowExecutionStatus.CANCEL_REQUESTED || flowStatus == FlowExecutionStatus.CANCELLED) {
            if (
                flow.getBatchId() != null &&
                nodes
                    .stream()
                    .anyMatch(
                        n ->
                            n.getStatus() == FlowNodeExecutionStatus.RUNNING &&
                            n.getLeaseExpiresAt() != null &&
                            n.getLeaseExpiresAt().isAfter(LocalDateTime.now(clock))
                    )
            ) return;
            for (SkillFlowNodeExecution node : nodes) {
                if (node.getStatus() == null || !node.getStatus().terminal()) {
                    node.setStatus(FlowNodeExecutionStatus.CANCELLED);
                    node.setCompletedAt(LocalDateTime.now(clock));
                    clearLease(node);
                    mapper.updateNodeExecution(node);
                }
            }
            flow.setStatus(FlowExecutionStatus.CANCELLED);
            flow.setSummaryJson(json(Map.of("cancelled", true)));
            releaseRepeatableGuard(flow);
            flow.setCompletedAt(LocalDateTime.now(clock));
            mapper.updateExecution(flow);
            if (flow.getBatchId() != null) dispatchRunnableNodes();
            return;
        }
        // 当前流程节点没有依赖关系时，所有 PENDING 节点都应并发入队；流程级
        // workerPermits 统一分配执行名额。
        for (SkillFlowNodeExecution node : nodes) {
            if (node.getStatus() == FlowNodeExecutionStatus.PENDING) {
                node.setStatus(FlowNodeExecutionStatus.QUEUED);
                mapper.updateNodeExecution(node);
            }
        }
        // 完成节点后立即尝试调度，避免依赖事件丢失时只能等待下一轮扫描。
        dispatchAfterCommit();
        // 全部节点终态:抢占汇总权(claimExecutionForSummary 保证只汇总一次)后收尾
        nodes = safeNodes(mapper.selectNodeExecutions(flow.getId()));
        if (
            !nodes.isEmpty() &&
            nodes.stream().allMatch(n -> n.getStatus() != null && n.getStatus().terminal()) &&
            mapper.claimExecutionForSummary(flow.getId()) == 1
        ) {
            SkillFlowExecution summarizing = mapper.selectFlowExecutionById(flow.getId());
            if (summarizing == null) throw new IllegalStateException("SummarizingExecutionMissing");
            finalizeFlow(summarizing, nodes);
        }
    }

    /** 全部节点终态后的收尾:定最终状态 -> 汇总+报告 -> 发通知。 */
    private void finalizeFlow(SkillFlowExecution flow, List<SkillFlowNodeExecution> nodes) {
        Objects.requireNonNull(flow, "FlowExecutionMissing");
        List<SkillFlowNodeExecution> safeNodeList = safeNodes(nodes);
        if (safeNodeList.isEmpty()) throw new IllegalStateException("FlowNodesMissing");
        boolean requiredFailed = safeNodeList
            .stream()
            .anyMatch(n -> Boolean.TRUE.equals(n.getRequired()) && n.getStatus() != FlowNodeExecutionStatus.SUCCESS);
        boolean anyFailed = safeNodeList.stream().anyMatch(n -> n.getStatus() != FlowNodeExecutionStatus.SUCCESS);
        // 必需节点失败 -> FAILED;仅非必需节点失败 -> PARTIAL_SUCCESS;全成功 -> SUCCESS
        flow.setStatus(
            requiredFailed
                ? FlowExecutionStatus.FAILED
                : anyFailed
                  ? FlowExecutionStatus.PARTIAL_SUCCESS
                  : FlowExecutionStatus.SUCCESS
        );
        try {
            FlowCompletionService.Summary summary = completionService.summarize(flow, safeNodeList);
            flow.setSummaryJson(summary.summaryJson());
            flow.setReportPath(summary.reportPath());
            if (flow.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC &&
                flow.getStatus() == FlowExecutionStatus.SUCCESS && summary.reportPath() == null) {
                flow.setStatus(FlowExecutionStatus.FAILED);
            }
        } catch (RuntimeException e) {
            // 汇总失败不吞掉执行结果:summary 里保留各节点状态明细
            FlowFailureDiagnostic diagnostic = FlowFailureDiagnostic.capture(e, "GENERATE_SUMMARY", flow.getId(), null);
            log.error(
                "Flow summary failed: errorId={}, stage={}, flowId={}",
                diagnostic.errorId(),
                diagnostic.stage(),
                flow.getId(),
                e
            );
            flow.setSummaryJson(
                json(
                    Map.of(
                        "summaryError",
                        diagnostic.displayMessage(),
                        "nodes",
                        safeNodeList
                            .stream()
                            .map(n ->
                                Map.of(
                                    "nodeKey",
                                    Objects.toString(n.getNodeKey(), ""),
                                    "nodeName",
                                    n.getNodeName() == null || n.getNodeName().isBlank()
                                        ? Objects.toString(n.getSkillName(), "")
                                        : n.getNodeName(),
                                    "status",
                                    statusName(n),
                                    "error",
                                    Objects.toString(n.getErrorMessage(), "")
                                )
                            )
                            .toList()
                    )
                )
            );
            if (flow.getStatus() == FlowExecutionStatus.SUCCESS) flow.setStatus(FlowExecutionStatus.FAILED);
        }
        flow.setCompletedAt(LocalDateTime.now(clock));
        releaseRepeatableGuard(flow);
        mapper.updateExecution(flow);
        try {
            completionService.sendInitial(flow);
        } catch (RuntimeException e) {
            // 通知是终态后的附加动作，失败不能反向污染最后一个已成功节点。
            FlowFailureDiagnostic diagnostic = FlowFailureDiagnostic.capture(
                e,
                "SEND_NOTIFICATION",
                flow.getId(),
                null
            );
            log.error(
                "Flow notification failed: errorId={}, stage={}, flowId={}",
                diagnostic.errorId(),
                diagnostic.stage(),
                flow.getId(),
                e
            );
        }
        // 当前对象结束后立即推进下一个对象，定时扫描作为恢复兜底。
        if (flow.getBatchId() != null) dispatchRunnableNodes();
    }

    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void retrySummary(Long flowId) {
        SkillFlowExecution retryCandidate = mapper.selectFlowExecutionById(flowId);
        if (retryCandidate != null && retryCandidate.getBatchId() != null) teamReports.checkRetry(retryCandidate);
        SkillFlowExecution flow = mapper.selectFlowExecutionForUpdate(flowId);
        requireRetryableAutomaticExecution(flow);
        if (
            flow == null ||
            flow.getStatus() == null ||
            !(
                flow.getStatus() == FlowExecutionStatus.SUCCESS ||
                flow.getStatus() == FlowExecutionStatus.FAILED ||
                flow.getStatus() == FlowExecutionStatus.PARTIAL_SUCCESS
            )
        ) throw new IllegalStateException("执行当前不可重新生成汇总");
        List<SkillFlowNodeExecution> nodes = safeNodes(mapper.selectNodeExecutions(flowId));
        if (nodes.isEmpty()) throw new IllegalStateException("FlowNodesMissing");
        if (
            nodes.stream().anyMatch(n -> n.getStatus() == null || !n.getStatus().terminal())
        ) throw new IllegalStateException("节点尚未全部结束");
        if (
            flow.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC &&
            ((flow.getReportPath() != null && !flow.getReportPath().isBlank()) ||
                nodes.stream().anyMatch(n -> n.getStatus() != FlowNodeExecutionStatus.SUCCESS))
        ) throw new IllegalStateException("自动执行仅在节点全部成功且报告未生成时可重新生成汇总");
        flow.setStatus(FlowExecutionStatus.SUMMARIZING);
        flow.setSummaryJson(null);
        flow.setReportPath(null);
        flow.setCompletedAt(null);
        mapper.updateExecution(flow);
        finalizeFlow(flow, nodes);
    }

    /**
     * 手动重跑单个节点。
     *
     * <p>该方法只负责把节点恢复为可调度状态，并唤醒调度器；真正的节点执行仍由
     * {@link #dispatchRunnableNodes()} 认领后提交给 worker 线程池完成。
     *
     * <p>允许从已经结束的流程中重跑，也允许在 RUNNING 流程中重跑已经结束的节点；
     * 正在执行或等待执行的节点不能重复重跑，避免同一节点产生并发执行。
     *
     * @param flowId 节点所属的流程执行 ID
     * @param nodeId 要重跑的节点执行 ID
     */
    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void retryNode(Long flowId, Long nodeId) {
        // 锁定流程记录，串行化同一流程上的重跑、取消等状态修改。
        SkillFlowExecution retryCandidate = mapper.selectFlowExecutionById(flowId);
        if (retryCandidate != null && retryCandidate.getBatchId() != null) teamReports.checkRetry(retryCandidate);
        SkillFlowExecution flow = mapper.selectFlowExecutionForUpdate(flowId);
        requireRetryableAutomaticExecution(flow);
        SkillFlowNodeExecution node = mapper.selectNodeExecution(nodeId);
        // 同时校验节点归属，防止拿其他流程的 nodeId 发起重跑。
        if (
            flow == null || node == null || !Objects.equals(flowId, node.getFlowExecutionId())
        ) throw new IllegalArgumentException("节点不存在");
        // 流程必须仍在运行，或已经进入某个终态；中间状态（例如汇总中）不允许重跑。
        if (
            flow.getStatus() == null ||
            (!flow.getStatus().terminal() && flow.getStatus() != FlowExecutionStatus.RUNNING)
        ) throw new IllegalStateException("执行当前不可重跑");
        // 仅终态节点可重跑，避免覆盖正在运行节点的租约、结果或尝试次数。
        if (!hasTerminalStatus(node)) throw new IllegalStateException("节点当前不可重跑");
        if (flow.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC && !isFailedOrBlocked(node)) {
            throw new IllegalStateException("自动执行仅允许重跑失败或阻塞的节点");
        }
        // 清空上次执行的结果、错误、时间和租约，并恢复完整重试预算。
        resetForRetry(node);
        // 手动重跑单个节点 = 明确要求重新执行,绕过节点缓存(否则会直接秒回上次的缓存结果)。
        refreshRequested.add(nodeId);
        mapper.updateNodeExecution(node);
        // 终态流程必须先恢复为 RUNNING，否则 FlowNodeClaimService 会拒绝认领 QUEUED 节点，
        // 节点将永久停在“排队中”。旧汇总也已失效，等待节点完成后重新生成。
        flow.setStatus(FlowExecutionStatus.RUNNING);
        flow.setSummaryJson(null);
        flow.setReportPath(null);
        flow.setCompletedAt(null);
        mapper.updateExecution(flow);
        // 重新计算流程状态并放行满足依赖条件的节点。
        advance(flowId);
    }

    /**
     * 批量重跑失败节点:FAILED/BLOCKED 节点按原执行顺序重置,
     * 首个直接 QUEUED,其余 PENDING 由 advance 顺序放行(与首跑的串行模型一致)。
     *
     * @return 本次重跑的节点数
     */
    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public int retryFailedNodes(Long flowId) {
        SkillFlowExecution retryCandidate = mapper.selectFlowExecutionById(flowId);
        if (retryCandidate != null && retryCandidate.getBatchId() != null) teamReports.checkRetry(retryCandidate);
        SkillFlowExecution flow = mapper.selectFlowExecutionForUpdate(flowId);
        requireRetryableAutomaticExecution(flow);
        if (
            flow == null ||
            (flow.getStatus() != FlowExecutionStatus.FAILED && flow.getStatus() != FlowExecutionStatus.PARTIAL_SUCCESS)
        ) throw new IllegalStateException("执行当前不可批量重跑");
        List<SkillFlowNodeExecution> failed = safeNodes(mapper.selectNodeExecutions(flowId))
            .stream()
            .filter(FlowCoordinator::isFailedOrBlocked)
            .toList();
        if (failed.isEmpty()) throw new IllegalStateException("没有可重跑的失败任务");
        for (SkillFlowNodeExecution node : failed) {
            resetForRetry(node);
            // 批量重试的失败节点全部重新入队，交由并发上限和 claim 事务统一调度。
            node.setStatus(FlowNodeExecutionStatus.QUEUED);
            mapper.updateNodeExecution(node);
        }
        flow.setStatus(FlowExecutionStatus.RUNNING);
        flow.setSummaryJson(null);
        flow.setReportPath(null);
        flow.setCompletedAt(null);
        mapper.updateExecution(flow);
        // 先推进一次状态，再立即扫描；即使首轮 worker 许可暂时不足，定时扫描也能继续认领。
        advance(flowId);
        return failed.size();
    }

    public record BatchScript(String scriptId, int nodeCount, List<Long> executionIds) {}

    public List<BatchScript> batchScripts(Long flowId, String batchId, String userId) {
        requireOwnedTeamBatch(mapper.selectObjectBatch(flowId, batchId), userId);
        return describeScripts(mapper.selectBatchScriptNodes(flowId, batchId, null));
    }

    public List<BatchScript> executionScripts(Long executionId, String userId) {
        requireReportProcessScriptRerun(mapper.selectFlowExecutionById(executionId), userId);
        return describeScripts(safeNodes(mapper.selectNodeExecutions(executionId)));
    }

    public record ScriptSelectionPreview(
        List<BatchScript> scripts,
        Map<Long, String> reportNames,
        Map<String, Map<Long, Long>> nodeCounts
    ) {}

    public ScriptSelectionPreview batchScriptPreview(Long flowId, String batchId, String userId) {
        List<SkillFlowExecution> batch = mapper.selectObjectBatch(flowId, batchId);
        requireOwnedTeamBatch(batch, userId);
        requireFinishedBatch(batch);
        Map<Long, String> reportNames = new LinkedHashMap<>();
        batch.forEach(execution -> reportNames.put(execution.getId(), FlowReportNaming.baseTitle(execution)));
        List<SkillFlowNodeExecution> nodes = mapper.selectBatchScriptNodes(flowId, batchId, null);
        Map<String, Map<Long, Long>> counts = new LinkedHashMap<>();
        for (SkillFlowNodeExecution node : nodes) {
            String scriptId = node.getScriptId();
            if (scriptId != null && !scriptId.isBlank()) {
                counts.computeIfAbsent(scriptId, key -> new LinkedHashMap<>())
                    .merge(node.getFlowExecutionId(), 1L, Long::sum);
            }
        }
        return new ScriptSelectionPreview(describeScripts(nodes), reportNames, counts);
    }

    private static void requireFinishedBatch(List<SkillFlowExecution> batch) {
        if (batch.stream().anyMatch(execution -> !execution.getStatus().terminal())) {
            throw new IllegalStateException("请等待本批次全部结束再重跑");
        }
    }

    private static List<BatchScript> describeScripts(List<SkillFlowNodeExecution> nodes) {
        return nodes.stream()
            .filter(node -> node.getScriptId() != null && !node.getScriptId().isBlank())
            .collect(java.util.stream.Collectors.groupingBy(
                SkillFlowNodeExecution::getScriptId, LinkedHashMap::new, java.util.stream.Collectors.toList()
            )).entrySet().stream()
            .map(entry -> new BatchScript(entry.getKey(), entry.getValue().size(),
                entry.getValue().stream().map(SkillFlowNodeExecution::getFlowExecutionId).distinct().toList()))
            .toList();
    }

    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void rerunBatchScripts(Long flowId, String batchId, String userId, List<String> requestedIds) {
        Set<String> scriptIds = selectedScriptIds(requestedIds);
        if (flowId == null || batchId == null || batchId.isBlank()) {
            throw new IllegalArgumentException("请选择本批次使用的脚本");
        }
        teamReports.lock(flowId);
        List<SkillFlowExecution> batch = mapper.selectObjectBatchForUpdate(flowId, batchId);
        requireOwnedTeamBatch(batch, userId);
        requireFinishedBatch(batch);
        teamReports.checkRetry(batch.get(0));

        rerunScripts(batch, mapper.selectBatchScriptNodes(flowId, batchId, scriptIds), scriptIds);
    }

    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void rerunExecutionScripts(Long executionId, String userId, List<String> requestedIds) {
        Set<String> scriptIds = selectedScriptIds(requestedIds);
        SkillFlowExecution candidate = mapper.selectFlowExecutionById(executionId);
        requireReportProcessScriptRerun(candidate, userId);
        SkillFlowExecution execution = mapper.selectFlowExecutionForUpdate(executionId);
        requireReportProcessScriptRerun(execution, userId);
        if (!execution.getStatus().terminal()) throw new IllegalStateException("请等待本次执行结束再重跑");
        List<SkillFlowNodeExecution> nodes = safeNodes(mapper.selectNodeExecutions(executionId)).stream()
            .filter(node -> node.getScriptId() != null && scriptIds.contains(node.getScriptId()))
            .toList();
        rerunScripts(List.of(execution), nodes, scriptIds);
    }

    private static Set<String> selectedScriptIds(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("请选择要重跑的脚本");
        }
        return new java.util.LinkedHashSet<>(ids);
    }

    private void rerunScripts(List<SkillFlowExecution> executions, List<SkillFlowNodeExecution> nodes, Set<String> scriptIds) {
        Set<String> matched = nodes.stream().map(SkillFlowNodeExecution::getScriptId)
            .collect(java.util.stream.Collectors.toSet());
        if (!matched.equals(scriptIds)) throw new IllegalArgumentException("所选脚本不全在本次执行范围内，请刷新后重试");
        if (nodes.stream().anyMatch(node -> !hasTerminalStatus(node))) {
            throw new IllegalStateException("所选脚本还有未结束的节点");
        }
        Set<Long> affected = nodes.stream().map(SkillFlowNodeExecution::getFlowExecutionId)
            .collect(java.util.stream.Collectors.toSet());

        for (SkillFlowNodeExecution node : nodes) {
            resetForRetry(node);
            node.setArtifactPath(null);
            mapper.updateNodeExecution(node);
        }
        for (SkillFlowExecution execution : executions) {
            if (!affected.contains(execution.getId())) continue;
            execution.setScriptRerun(true);
            execution.setStatus(FlowExecutionStatus.QUEUED);
            execution.setCancelRequestedAt(null);
            execution.setSummaryJson(null);
            execution.setReportPath(null);
            execution.setCompletedAt(null);
            mapper.updateExecution(execution);
        }
        events.publishEvent(new FlowQueuedEvent(nodes.get(0).getFlowExecutionId()));
    }

    private static void requireOwnedTeamBatch(List<SkillFlowExecution> batch, String userId) {
        if (batch.isEmpty() || batch.stream().anyMatch(execution ->
            !"团队报告".equals(FlowReportNaming.value(execution, "report_type")))) {
            throw new IllegalArgumentException("团队报告批次不存在");
        }
        batch.forEach(execution -> requireScriptRerunOwner(execution, userId));
    }

    private static void requireReportProcessScriptRerun(SkillFlowExecution execution, String userId) {
        requireScriptRerunOwner(execution, userId);
        if (execution.getFlowId() != null) {
            throw new IllegalArgumentException("长任务仅支持在团队报告批次中按脚本重跑");
        }
    }

    private static void requireScriptRerunOwner(SkillFlowExecution execution, String userId) {
        if (execution == null) throw new IllegalArgumentException("执行记录不存在");
        if (userId == null || userId.isBlank() || !Objects.equals(userId, execution.getTriggerUserId())) {
            throw new IllegalStateException("FlowAccessDenied: 仅本次执行触发人可按脚本重跑");
        }
    }

    /** 对未发送正式报告的成功自动执行，沿用原执行快照重新运行全部节点。 */
    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void rerunUnsentAutomaticExecution(Long flowId) {
        SkillFlowExecution candidate = mapper.selectFlowExecutionById(flowId);
        if (candidate != null && candidate.getBatchId() != null) teamReports.checkRetry(candidate);
        SkillFlowExecution flow = mapper.selectFlowExecutionForUpdate(flowId);
        if (flow == null || !FlowCompletionService.canRerunUnsentAutomaticExecution(flow, mapper)) {
            throw new IllegalStateException("仅自动执行成功且未发送正式报告时可整次重跑");
        }
        List<SkillFlowNodeExecution> nodes = safeNodes(mapper.selectNodeExecutions(flowId));
        if (nodes.isEmpty() || nodes.stream().anyMatch(node -> !hasTerminalStatus(node))) {
            throw new IllegalStateException("当前执行没有可重跑的节点");
        }
        for (SkillFlowNodeExecution node : nodes) {
            resetForRetry(node);
            refreshRequested.add(node.getId());
            mapper.updateNodeExecution(node);
        }
        flow.setStatus(FlowExecutionStatus.QUEUED);
        flow.setSummaryJson(null);
        flow.setReportPath(null);
        flow.setStartedAt(null);
        flow.setCompletedAt(null);
        mapper.updateExecution(flow);
        dispatchAfterCommit();
    }

    private static void requireRetryableAutomaticExecution(SkillFlowExecution flow) {
        if (flow == null || flow.effectiveTriggerType() != FlowTriggerType.AUTO_METRIC) return;
        if (flow.getStatus() != FlowExecutionStatus.FAILED && flow.getStatus() != FlowExecutionStatus.PARTIAL_SUCCESS) {
            throw new IllegalStateException("自动触发的长任务仅允许恢复失败或部分成功的执行");
        }
    }

    private static boolean isFailedOrBlocked(SkillFlowNodeExecution node) {
        return node.getStatus() == FlowNodeExecutionStatus.FAILED || node.getStatus() == FlowNodeExecutionStatus.BLOCKED;
    }

    /** 重置节点为待执行:清空结果/错误/租约,并归零尝试次数,让重跑重新获得完整的重试预算。 */
    private void resetForRetry(SkillFlowNodeExecution node) {
        // 保留 resolvedScriptParamsJson：同一执行重跑仍使用首次冻结的实际参数。
        node.setStatus(FlowNodeExecutionStatus.QUEUED);
        node.setAttemptCount(0);
        node.setNextRunAt(null);
        node.setCompletedAt(null);
        node.setStartedAt(null);
        node.setErrorCode(null);
        node.setErrorMessage(null);
        node.setResultJson(null);
        clearLease(node);
    }

    /** 跨天兜底:数据日期已过但还在等指标的执行,整体判 METRIC_TIMEOUT 失败并通知。 */
    private void expirePreviousDays() {
        LocalDate today = LocalDate.now(clock);
        // 等指标执行的判死只发生在"跨天"时刻:数据日期 < 今天 说明这一天已经过去,
        // 指标再也不会为那个日期就绪(就绪记录按天登记,过期作废)。
        List<SkillFlowExecution> waiting = mapper.selectWaitingExecutions(schedulerGuard.isAllowed());
        for (SkillFlowExecution flow : waiting == null ? List.<SkillFlowExecution>of() : waiting) {
            // data_date 为空按今天处理(老数据容错),不误杀
            LocalDate dataDate = flow.getDataDate() == null ? today : flow.getDataDate();
            if (!dataDate.isBefore(today)) continue; // 今天或未来的执行,不归跨天兜底管
            // 该执行下所有未终态的节点统一判 BLOCKED(依赖指标超时),错误码 METRIC_TIMEOUT
            for (SkillFlowNodeExecution node : safeNodes(mapper.selectNodeExecutions(flow.getId()))) {
                if (node.getStatus() == null || !node.getStatus().terminal()) {
                    node.setStatus(FlowNodeExecutionStatus.BLOCKED);
                    node.setErrorCode("METRIC_TIMEOUT");
                    node.setCompletedAt(LocalDateTime.now(clock));
                    mapper.updateNodeExecution(node);
                }
            }
            // 流程整体落 FAILED,summary 里记录超时错误码和缺失指标明细,便于排查哪天哪个指标没来
            flow.setStatus(FlowExecutionStatus.FAILED);
            flow.setSummaryJson(
                json(
                    Map.of(
                        "errorCode",
                        "METRIC_TIMEOUT",
                        "missingMetrics",
                        Objects.toString(flow.getMissingMetricsJson(), "")
                    )
                )
            );
            releaseRepeatableGuard(flow); // 释放幂等 guard,当天/以后可再次触发
            flow.setCompletedAt(LocalDateTime.now(clock));
            mapper.updateExecution(flow);
            // 发通知告知失败(通知失败不影响状态,发送内部自行兜底)
            completionService.sendInitial(flow);
        }
    }

    private void cancel(SkillFlowNodeExecution node, SkillFlowExecution flow) {
        node.setStatus(FlowNodeExecutionStatus.CANCELLED);
        node.setCompletedAt(LocalDateTime.now(clock));
        clearLease(node);
        mapper.updateNodeExecution(node);
        if (flow != null) advance(flow.getId());
    }

    /**
     * 组装发给 AI 的最终问题:优先用 Skill 检索名——框架按检索名加载/调用 Skill
     * (见 DatabaseSkillRepository),单 Skill 任务 SkillJobScheduler 同样用检索名;
     * 检索名缺失时回退展示名,两者都为空才抛 SkillNameMissing(而不是 NPE)。
     * 查询侧兜底渲染共用同一格式。
     */
    static String buildPrompt(SkillFlowNodeExecution node, String renderedQuestion) {
        String skillName = node.getSkillRetrievalName();
        if (skillName == null || skillName.isBlank()) {
            skillName = node.getSkillName();
        }
        if (skillName == null || skillName.isBlank()) {
            throw new IllegalStateException("SkillNameMissing");
        }
        return "调用" + skillName.trim() + "，" + renderedQuestion;
    }

    /**
     * Python 节点直接执行注册脚本:不走 AI,参数为已解析的执行快照 script_params_json
     * (含动态时间配置解析结果, 见 {@link ScriptParamRuleService#resolve}),
     * 校验与执行复用 ScriptExecTool(同脚本调试运行链路);失败(exit!=0/拒绝执行)抛异常走重试分类。
     */
    private String runScriptDirect(SkillFlowNodeExecution node, Map<String, Object> params) {
        String scriptId = node.getScriptId() == null ? "" : node.getScriptId().trim();
        if (scriptId.isBlank()) {
            throw new IllegalStateException("ScriptIdMissing");
        }
        log.info(
            "skill-flow script execution: nodeId={} scriptId={} params={}",
            node.getId(),
            scriptId,
            params == null ? Map.of() : params
        );
        String output = scriptExecTool.executeForFlow(scriptId, params);
        String text = output == null ? "" : output;
        return checkedScriptOutput(text);
    }

    /** 已启动的脚本以进程退出码为准，缺陷描述中的“启动失败”等业务文字不能改变节点状态。 */
    static String checkedScriptOutput(String text) {
        Integer exit = ScriptExecOutputExtractor.exitCode(text);
        if (exit != null && exit != 0) {
            throw new IllegalStateException("ScriptFailed exit=" + exit + ": " + summarizeScriptFailure(text));
        }
        if (exit == null && ScriptExecOutputExtractor.isLaunchFailure(text)) {
            throw new IllegalStateException("ScriptRejected: " + summarizeScriptFailure(text));
        }
        // Python 节点写入汇总报告时只保留 stdout 的有效中间内容，去掉
        // ScriptExecTool 的 stdout/stderr 包络，避免把执行协议和错误尾部拼进报告。
        return extractScriptNodeOutput(text);
    }

    /**
     * Keeps the script envelope semantics intact: an explicitly empty stdout
     * must remain empty and must not fall back to the full text containing stderr.
     */
    static String extractScriptNodeOutput(String text) {
        return ScriptExecOutputExtractor.extractStdout(text == null ? "" : text);
    }

    static void validateNodeResult(String result, boolean scriptNode) {
        if (!scriptNode && (result == null || result.isBlank())) {
            throw new IllegalStateException("Skill returned empty result");
        }
    }

    /** 保留脚本执行头和异常末尾，避免大段报告正文挤掉 Python 回溯的最后一行。 */
    static String summarizeScriptFailure(String text) {
        final int limit = 500;
        if (text.length() <= limit) return text;

        String separator = "\n…（已省略中间输出）…\n";
        int head = 140;
        int tail = text.length() - (limit - head - separator.length());
        // 切分时避开 UTF-16 代理对，防止含表情的脚本输出在持久化时产生乱码。
        if (Character.isHighSurrogate(text.charAt(head - 1))) head--;
        if (Character.isLowSurrogate(text.charAt(tail))) tail++;
        return text.substring(0, head) + separator + text.substring(tail);
    }

    /**
     * 错误可重试分类:网络超时/连接失败/429/5xx/明确标注 temporary 的错误算可重试,
     * 沿 cause 链逐层检查;汇总收尾重试共用同一分类。
     */
    static boolean retryable(Throwable error) {
        //        Throwable current = error;
        //        while (current != null) {
        //            // 历史数据/框架状态异常可能表现为 NPE。允许一次恢复性重试，
        //            // 由 NODE_MAX_ATTEMPTS=2 严格限制总次数，避免无限循环。
        //            if (current instanceof NullPointerException) return true;
        //            if (current instanceof SocketTimeoutException || current instanceof ConnectException
        //                    || current instanceof TimeoutException) return true;
        //            String message = current.getMessage() == null ? "" : current.getMessage().toLowerCase();
        //            if (message.contains("429") || message.contains("rate limit")
        //                    || message.contains("timeout") || message.contains("temporar")
        //                    || message.matches(".*\\b5\\d\\d\\b.*")) return true;
        //            current = current.getCause();
        //        }
        //        return false;
        return true;
    }

    private String json(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 从 AI 事件流提取回答文本:优先取最终结果,否则拼接增量 delta。 */
    private String extract(List<AgentEvent> events) {
        if (events == null) return "";
        for (AgentEvent event : events) {
            if (event instanceof AgentResultEvent result && result.getResult() != null) {
                String textContent = result.getResult().getTextContent();
                if (textContent != null && !textContent.isBlank()) return textContent;
            }
        }
        StringBuilder text = new StringBuilder();
        for (AgentEvent event : events) {
            if (event instanceof TextBlockDeltaEvent delta && delta.getDelta() != null) text.append(delta.getDelta());
        }
        return text.toString();
    }

    private void clearLease(SkillFlowNodeExecution node) {
        node.setLeaseOwner(null);
        node.setLeaseExpiresAt(null);
    }

    /**
     * 流程终态后释放幂等 guard,让同 guard key(用户:会话:流程:日期)能再次触发新一轮执行。
     *
     * <p>对所有触发类型一律释放(含 AUTO_METRIC):执行活跃期间 guard 保留,并发重复触发仍被
     * createExecution 的幂等复用挡住;终态后不清会导致当天后续触发被终态记录永久占用,
     * selectActiveExecution 不区分状态,复用到终态记录后静默不创建新执行。</p>
     */
    private void releaseRepeatableGuard(SkillFlowExecution flow) {
        flow.setActiveGuardKey(null);
    }

    /** 回写尝试(audit)记录的最终结果。 */
    private void completeAudit(
        SkillFlowNodeAttempt attempt,
        FlowNodeAttemptStatus status,
        boolean retryable,
        String code,
        String message,
        LocalDateTime started
    ) {
        attempt.setStatus(status);
        attempt.setRetryable(retryable);
        attempt.setErrorCode(code);
        attempt.setErrorMessage(message);
        attempt.setCompletedAt(LocalDateTime.now(clock));
        attempt.setDurationMs(Duration.between(started, attempt.getCompletedAt()).toMillis());
        mapper.updateAttempt(attempt);
    }

    private static String errorMessage(Exception e) {
        return e.getMessage() == null
            ? e.getClass().getSimpleName()
            : e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    static List<SkillFlowNodeExecution> safeNodes(List<SkillFlowNodeExecution> nodes) {
        return nodes == null ? List.of() : nodes.stream().filter(Objects::nonNull).toList();
    }

    static String requireText(String value, String errorMessage) {
        if (value == null || value.isBlank()) throw new IllegalStateException(errorMessage);
        return value;
    }

    private static String resolveExecutionIp() {
        try {
            var interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                if (!network.isUp() || network.isLoopback() || network.isVirtual()) continue;
                var addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            log.warn("Unable to resolve execution host IP", e);
            return "UNKNOWN";
        }
    }

    static String statusName(SkillFlowNodeExecution node) {
        return node == null || node.getStatus() == null ? "UNKNOWN" : node.getStatus().name();
    }

    static boolean hasTerminalStatus(SkillFlowNodeExecution node) {
        return node != null && node.getStatus() != null && node.getStatus().terminal();
    }

    @PreDestroy
    void shutdown() {
        dispatchWorker.shutdown();
        workers.shutdown();
        recoveryWorkers.shutdown();
    }
}
