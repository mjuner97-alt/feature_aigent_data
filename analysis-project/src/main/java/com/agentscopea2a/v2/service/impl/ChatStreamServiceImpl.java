
package com.agentscopea2a.v2.service.impl;

import cn.hutool.core.util.ObjectUtil;
import com.agentscopea2a.dto.ChatRequest;
import com.agentscopea2a.dto.QuestionAnswerDto;
import com.agentscopea2a.dto.response.*;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.hooks.ScriptExecOutputExtractor;
import com.agentscopea2a.v2.skills.DirectSkillExecutor;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import com.agentscopea2a.mapper.gaussCommon.MainAgentMapper;
import com.agentscopea2a.v2.artifact.ArtifactContext;
import com.agentscopea2a.v2.artifact.ArtifactStore;
import com.agentscopea2a.v2.memory.EpisodicMemory;
import com.agentscopea2a.v2.runner.HarnessA2aRunnerV2;
import com.agentscopea2a.v2.service.ChatStreamService;
import com.agentscopea2a.v2.service.ChatRuntimeConfig;
import com.agentscopea2a.v2.service.ChatRuntimeConfigService;
import com.agentscopea2a.v2.service.ChatStreamTimeouts;
import com.agentscopea2a.v2.service.ChatStreamTimeoutWatchdog;
import com.agentscopea2a.v2.tools.ToolResultRegistry;
import com.agentscopea2a.v2.hooks.ChatScriptExecResultHook;
import com.agentscopea2a.v2.trace.collector.TraceSession;
import com.agentscopea2a.v2.trace.assembler.TraceAssembler;
import com.agentscopea2a.v2.trace.model.AssembledTrace;
import com.agentscopea2a.v2.trace.writer.TraceBatchWriter;
import com.agentscopea2a.util.AiChatMonitor;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.message.TextBlock;
import io.agentscope.harness.agent.sandbox.SandboxException;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.agentscopea2a.v2.config.AiChatRuntimeConfigKeys.CHUNK_GAP_TIMEOUT_SECONDS;
import static com.agentscopea2a.v2.config.AiChatRuntimeConfigKeys.SCRIPT_EXEC_ENABLED;

/**
 * 流式聊天服务实现，基于 SSE 推送 Agent 事件流
 */
@Service
public class ChatStreamServiceImpl implements ChatStreamService {

    private static final String IN_FLIGHT_NOTICE = "当前会话正在处理中，请等待本次回答完成后再试。";
    private static final String EMPTY_MODEL_COMPLETION_MESSAGE = "模型返回为空,请稍后重试...";
    /**
     * 同会话并发拒绝前的宽限等待（秒）。客户端"终止"是断连式取消：服务端要等旧流下一次
     * SSE 写失败才会感知并触发 cleanup（cleanup 第 5 步 complete {@code completion()}）。
     * 撞上"马上就要被清理的旧条目"时，先在宽限期内等旧调用终止，终止即放行本次新提问，
     * 避免"点了终止马上重问"被误拒。
     */
    private static final long IN_FLIGHT_GRACE_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ChatStreamServiceImpl.class);
    private static final Logger llmTraceLog = LoggerFactory.getLogger("llm.trace");
    /**
     * 看门狗时间60s
     * 容器 async 超时兜底：比看门狗晚 60 秒，正常情况永不触发。
     * 真正的超时处理由 {@link #SSE_TIMEOUT_WATCHDOG} 负责——容器超时触发时响应已被销毁，
     * emitter.send 必然失败（连接已关），前端收不到任何事件；看门狗在连接存活期间
     * 主动下发超时错误再 complete，前端才能收到。
     */
    private static final long CONTAINER_TIMEOUT_GRACE = 60_000L;

    /**
     * SSE 超时看门狗调度器：守护线程，到点后先发 error 事件再关连接。
     * 单线程即可（任务只做 send + complete，耗时毫秒级）。
     */
    private static final ScheduledExecutorService SSE_TIMEOUT_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sse-timeout-watchdog");
                t.setDaemon(true);
                return t;
            });

    /** 默认 agent 身份字段（请求未带时回填），与 v1 保持一致 */
    private static final String DEFAULT_AGENT_ID = "7";
    private static final String DEFAULT_AGENT_NAME = "数字QA助手";
    private static final String DEFAULT_FROM_TYPE = "HXY";

    private final HarnessA2aRunnerV2 runner;
    private final ArtifactStore artifactStore;
    private final EpisodicMemory episodicMemory;
    private final TraceAssembler traceAssembler;
    private final TraceBatchWriter traceBatchWriter;
    private final ToolResultRegistry toolResultRegistry;
    private final ChatRuntimeConfigService chatRuntimeConfigService;
    private final AiChatMonitor aiChatMonitor;
    private final DimensionStateManager dimensionStateManager;
    private final DirectSkillExecutor directSkillExecutor;
    private final ScriptExecTool scriptExecTool;
    /** §10.4 两段式挂接缝 (1A-2d); optional 注入 — 测试直接构造本类时可为 null (等价 flag OFF)。 */
    private volatile com.agentscopea2a.v2.router.DirectRouteSeam directRouteSeam;
    /** 1A-8 Probe 执行器 (只读探测, PROBE_THEN_AGENT 轮); optional 注入。 */
    private volatile com.agentscopea2a.v2.probe.DirectProbeExecutor directProbeExecutor;
    /** 1A-6 Probe 证据暂存 (Probe 轮 put, EvidenceInjectionHook 读, 轮末 clear); optional 注入。 */
    private volatile com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore;
    /** 满足度判定终局化 (docs/202612 方案 §4); optional 注入 — flag OFF / 测试直构时为 null。 */
    private volatile com.agentscopea2a.v2.probe.ProbeSatisfactionJudge probeSatisfactionJudge;
    /** iform 弹窗表单配置服务 (2026/12/15 方案A: chat 请求带 scriptId 时直执行); optional 注入。 */
    private volatile com.agentscopea2a.v2.iform.IformFormConfigService iformFormConfigService;

    /** qform 问数模块配置服务 (2026/12/21 问数方案 §7.2: chat scripts 数组直执行); optional 注入。 */
    private volatile com.agentscopea2a.v2.qform.QFormModuleConfigService qFormModuleConfigService;

    /** qform 管线参数组装开关 (2026/12/28 方案B): ON 时 scripts 数组仅作路由钉, 参数走 NL 同源
     *  管线 (planForScripts); OFF = 存量前端参数轨 (normalizeScriptParams)。默认 false 灰度。 */
    @org.springframework.beans.factory.annotation.Value("${qform.pipeline-params.enabled:false}")
    private boolean qformPipelineParamsEnabled;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQFormModuleConfigService(
            com.agentscopea2a.v2.qform.QFormModuleConfigService qFormModuleConfigService) {
        this.qFormModuleConfigService = qFormModuleConfigService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDirectRouteSeam(com.agentscopea2a.v2.router.DirectRouteSeam directRouteSeam) {
        this.directRouteSeam = directRouteSeam;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDirectProbeExecutor(
            com.agentscopea2a.v2.probe.DirectProbeExecutor directProbeExecutor) {
        this.directProbeExecutor = directProbeExecutor;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProbeEvidenceStore(
            com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore) {
        this.probeEvidenceStore = probeEvidenceStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProbeSatisfactionJudge(
            com.agentscopea2a.v2.probe.ProbeSatisfactionJudge probeSatisfactionJudge) {
        this.probeSatisfactionJudge = probeSatisfactionJudge;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setIformFormConfigService(
            com.agentscopea2a.v2.iform.IformFormConfigService iformFormConfigService) {
        this.iformFormConfigService = iformFormConfigService;
    }

    @Autowired
    private MainAgentMapper mainAgentMapper;

    /** /ai/chat 回答末尾追加的管理后台地址(md),留空则不追加。见 application.properties harness.chat.management-url */
    @Value("${harness.chat.management-url:}")
    private String managementUrl;


    private final String AGENT_RETURN_NAME = "分析执行智能体";



    /**
     * 按 {@code "<userId>:<conversationId>"} 维度记录进行中的调用。
     * 用于：
     * <ul>
     *   <li>同会话并发请求拒绝（putIfAbsent 语义）</li>
     *   <li>{@code /v2/ai/chat/interrupt} 端点查找当前订阅、等待其清理完成</li>
     * </ul>
     */
    private final ConcurrentHashMap<String, InFlightCall> inFlightCalls = new ConcurrentHashMap<>();

    public ChatStreamServiceImpl(HarnessA2aRunnerV2 runner, ArtifactStore artifactStore,
                                 EpisodicMemory episodicMemory,
                                 TraceAssembler traceAssembler,
                                 TraceBatchWriter traceBatchWriter,
                                 ToolResultRegistry toolResultRegistry,
                                 ChatRuntimeConfigService chatRuntimeConfigService,
                                 AiChatMonitor aiChatMonitor,
                                 DimensionStateManager dimensionStateManager,
                                 DirectSkillExecutor directSkillExecutor,
                                 ScriptExecTool scriptExecTool) {
        this.runner = runner;
        this.artifactStore = artifactStore;
        this.episodicMemory = episodicMemory;
        this.traceAssembler = traceAssembler;
        this.traceBatchWriter = traceBatchWriter;
        this.toolResultRegistry = toolResultRegistry;
        this.chatRuntimeConfigService = chatRuntimeConfigService;
        this.aiChatMonitor = aiChatMonitor;
        this.dimensionStateManager = dimensionStateManager;
        this.directSkillExecutor = directSkillExecutor;
        this.scriptExecTool = scriptExecTool;
    }

    /**
     * 单次流式请求的上下文状态，参考 v1 ChatStreamServiceImpl 的 StreamContext 模式。
     * 把 per-request 的可变状态收拢成一个对象，便于 processChunk / handleStream* 统一访问。
     */
    private static class StreamContext {
        final SseEmitter emitter;
        final ChatRequest req;
        /** 累积所有"思考"内容（TextBlockDeltaEvent 流式 token），用于最终落库 */
        final StringBuilder thinkContent = new StringBuilder();
        /** 累积最终结果内容（AgentResultEvent 终止事件），成功时分片发送给前端 */
        final StringBuilder answerContent = new StringBuilder();
        /** 本次回答的稳定 UUID，沿用 conversationId，便于前端按对话追溯 */
        final String ansUUID;
        final String conversationId;
        final String userId;
        final String agentId;
        final String agentName;
        final String formType;
        /** RuntimeContext，供 cleanup 访问 artifactStore 等 */
        final RuntimeContext runtimeCtx;
        /** 用户原始消息，供 cleanup 组装 episodic session messages */
        final Msg userMsg;
        /** episodic session 维度标识 */
        final String episodicSessionId;
        /** 持有 Reactor Disposable，供 cleanup 取消订阅 */
        final AtomicReference<Disposable> subscription = new AtomicReference<>();
        /** 保证 cleanup 只执行一次（onCompletion / onTimeout / onError 可能多次触发） */
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        /** 请求级可切换超时控制器，供 cleanup 在正常完成时取消。 */
        final AtomicReference<ChatStreamTimeoutWatchdog> timeoutWatchdog = new AtomicReference<>();
        /** 是否已发送过"执行中"，用于保证"执行中"和"已执行"成对出现 */
        final AtomicBoolean hasSentExecuting = new AtomicBoolean(false);
        /** 是否已向前端发送过可见 think 内容（等待/工具提示或真实模型增量）。 */
        final AtomicBoolean hasSentVisibleThink = new AtomicBoolean(false);
        /** 已发生的模型调用轮数（ModelCallStartEvent 计数），用于多轮调用时提示第几轮。 */
        final AtomicInteger modelCallCount = new AtomicInteger(0);
        /** 请求级 Trace 会话，直接存储框架 AgentEvent，供 cleanup 组装 */
        final TraceSession traceCtx;
        final String requestId;
        final long monitorStartedAtNanos;
        /** Prevent duplicate terminal callbacks from inflating monitoring counters. */
        final AtomicBoolean monitorRecorded = new AtomicBoolean(false);

        StreamContext(SseEmitter emitter, ChatRequest req, RuntimeContext runtimeCtx, Msg userMsg, String episodicSessionId,
                      TraceSession traceCtx, String requestId) {
            this.emitter = emitter;
            this.req = req;
            this.runtimeCtx = runtimeCtx;
            this.userMsg = userMsg;
            this.episodicSessionId = episodicSessionId;
            this.conversationId = req.getConversationId();
            this.userId = req.getUserId();
            this.ansUUID = req.getConversationId();
            this.agentId = StringUtils.defaultIfBlank(req.getAgentId(), DEFAULT_AGENT_ID);
            this.agentName = StringUtils.defaultIfBlank(req.getAgentName(), DEFAULT_AGENT_NAME);
            this.formType = StringUtils.defaultIfBlank(req.getFromType(), DEFAULT_FROM_TYPE);
            this.traceCtx = traceCtx;
            this.requestId = requestId;
            this.monitorStartedAtNanos = System.nanoTime();
        }
    }

    /**
     * 响应策略：决定思考/文本/错误分别用哪套 DTO（参考 v1 ResponseStrategy 模式）。
     * <ul>
     *   <li>{@link #managerStrategy} - ThinkManagerResponseDto / TextManagerResponseDto，带 code/ansUUID/conversationId/fromType
     *   <li>{@link #publicStrategy}  - ThinkResponseDto / TextResponseDto，无 Manager 专属字段
     * </ul>
     * 是否传入 agentName 决定返回 DTO 风格（与 v1 判断逻辑一致）。
     */
    private interface ResponseStrategy {
        void sendThink(StreamContext ctx, ThinkPayload payload);
        void sendText(StreamContext ctx, TextPayload payload);
        void sendInFlight(SseEmitter emitter, ChatRequest req);
        void sendError(StreamContext ctx, Throwable error);
    }

    /** 复用 payload 的 content/action/topic 构造 ContentDto（参考 v1 contentOf）。 */
    private static ContentDto contentOf(ThinkPayload payload) {
        ContentDto contentDto = new ContentDto();
        contentDto.setContent(payload.getContent());
        contentDto.setAction(payload.getAction());
        contentDto.setTopic(payload.getTopic());
        return contentDto;
    }

    private final ResponseStrategy managerStrategy = new ResponseStrategy() {
        @Override
        public void sendThink(StreamContext ctx, ThinkPayload payload) {
            ThinkManagerResponseDto dto = new ThinkManagerResponseDto();
            dto.setData(contentOf(payload));
            dto.setFinish(payload.isFinish());
            dto.setCode(200);
            // 思考阶段的 ansUUID 使用独立 uuid，不依赖前端传入的 conversationId
            dto.setAnsUUID(ctx.ansUUID);
            dto.setConversationId(ctx.conversationId);
            dto.setFromType(ctx.formType);
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendText(StreamContext ctx, TextPayload payload) {
            TextManagerResponseDto dto = new TextManagerResponseDto();
            ContentDto contentDto = new ContentDto();
            contentDto.setContent(payload.getContent());
            contentDto.setAction("");
            contentDto.setTopic("");
            dto.setData(contentDto);
            dto.setFinish(payload.isFinish());
            dto.setCode(200);
            // 最终文本结果的 ansUUID 与 conversationId 一致，便于前端按对话追溯
            dto.setAnsUUID(ctx.ansUUID);
            dto.setConversationId(ctx.conversationId);
            dto.setFromType(ctx.formType);
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendInFlight(SseEmitter emitter, ChatRequest req) {
            TextManagerResponseDto dto = new TextManagerResponseDto();
            dto.setData(inFlightNoticeContent());
            dto.setFinish(true);
            dto.setCode(200);
            dto.setAnsUUID(req.getConversationId());
            dto.setConversationId(req.getConversationId());
            dto.setFromType(req.getFromType());
            safeSend(emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendError(StreamContext ctx, Throwable error) {
            TextManagerResponseDto dto = new TextManagerResponseDto();
            ContentDto contentDto = new ContentDto();
            contentDto.setContent(buildErrorMessage(error));
            dto.setData(contentDto);
            dto.setFinish(true);
            dto.setCode(500);
            dto.setAnsUUID(ctx.ansUUID);
            dto.setConversationId(ctx.conversationId);
            dto.setFromType(ctx.formType);
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }
    };

    private final ResponseStrategy publicStrategy = new ResponseStrategy() {
        @Override
        public void sendThink(StreamContext ctx, ThinkPayload payload) {
            ThinkResponseDto dto = new ThinkResponseDto();
            dto.setData(contentOf(payload));
            dto.setFinish(payload.isFinish());
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendText(StreamContext ctx, TextPayload payload) {
            TextResponseDto dto = new TextResponseDto();
            ContentDto contentDto = new ContentDto();
            contentDto.setContent(payload.getContent());
            contentDto.setAction("");
            contentDto.setTopic("");
            dto.setData(contentDto);
            dto.setFinish(payload.isFinish());
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendInFlight(SseEmitter emitter, ChatRequest req) {
            TextResponseDto dto = new TextResponseDto();
            dto.setData(inFlightNoticeContent());
            dto.setFinish(true);
            safeSend(emitter, dto, MediaType.APPLICATION_JSON);
        }

        @Override
        public void sendError(StreamContext ctx, Throwable error) {
            TextResponseDto dto = new TextResponseDto();
            ContentDto contentDto = new ContentDto();
            contentDto.setContent(buildErrorMessage(error));
            dto.setData(contentDto);
            dto.setFinish(true);
            safeSend(ctx.emitter, dto, MediaType.APPLICATION_JSON);
        }
    };

    /**
     * 统一流式入口（参考 v1 stream 模式）。
     *
     * <p>是否传入 agentName 决定返回 DTO 风格：
     * <ul>
     *   <li>有 agentName  -> Manager 风格（ThinkManagerResponseDto / TextManagerResponseDto）
     *   <li>无 agentName  -> Public 风格（ThinkResponseDto / TextResponseDto），并回填默认 agentId/agentName/fromType
     * </ul>
     * 判断必须在回填默认值之前，否则会被默认值覆盖（与 v1 一致）。
     */
    @Override
    public SseEmitter stream(ChatRequest req) {
        long requestStartedAtNanos = System.nanoTime();
        // 判断 managerMode 必须在回填默认值之前，否则会被默认值覆盖
        boolean managerMode = StringUtils.isNoneEmpty(req.getAgentName());
        if (!managerMode) {
            req.setAgentId(DEFAULT_AGENT_ID);
            req.setAgentName(DEFAULT_AGENT_NAME);
            req.setFromType(DEFAULT_FROM_TYPE);
        }
        ResponseStrategy strategy = managerMode ? managerStrategy : publicStrategy;

        String text = req.getQuestion();
        String userId = req.getUserId();
        String conversationId = req.getConversationId();

        // iform 弹窗表单直执行轨（2026/12/15 方案A）：chat 请求携带 scriptId 结构化载荷时
        // 跳过 NLP 维度管线（clarify 消费/登记、planAll），参数经 normalizeSubmit 白名单
        // 重过滤后走 runDirectExecution 复用 script_exec SSE 渲染。
        boolean iformExec = StringUtils.isNotBlank(req.getScriptId());
        boolean qformExec = req.getScripts() != null && !req.getScripts().isEmpty();
        boolean structuredExec = iformExec || qformExec;

        ChatRuntimeConfig runtimeConfig =
                chatRuntimeConfigService.resolve(userId, conversationId);
        ChatStreamTimeouts streamTimeouts = ChatStreamTimeouts.from(runtimeConfig);
        ModelUtils.configureChunkGapTimeoutSeconds(
                runtimeConfig.getIntOrDefault(CHUNK_GAP_TIMEOUT_SECONDS, 120));

        // 容器级超时比看门狗晚 60 秒，只做兜底；真正的超时处理走下方看门狗。
        SseEmitter emitter = new SseEmitter(streamTimeouts.analysisTimeoutMs() + CONTAINER_TIMEOUT_GRACE);

        // 构造调用键：同一 (userId, conversationId) 只允许一个进行中的流式调用
        String callKey = callKey(userId, conversationId);
        InFlightCall inFlight = new InFlightCall();
        // putIfAbsent：若已存在同会话的进行中调用，直接拒绝，防止并发覆盖 / 重复消耗 LLM token
        InFlightCall existing = inFlightCalls.putIfAbsent(callKey, inFlight);
        if (existing != null) {
//            // 宽限期等待：旧调用可能在客户端断连后马上被 cancel 清理（completion 由 cleanup
//            // 在 remove 之后 complete），等它终止就放行本次新提问，而不是立刻拒绝。
//            boolean oldEnded = false;
//            try {
//                existing.completion().get(IN_FLIGHT_GRACE_SECONDS, TimeUnit.SECONDS);
//                oldEnded = true;
//            } catch (TimeoutException te) {
//                // 旧调用确实还在跑 → 走拒绝
//            } catch (Exception e) {
//                log.warn("in-flight completion wait failed for sessionId={}: {}", conversationId, e.getMessage());
//            }
//            // 放行条件：旧调用已终止 且 成功抢到标记（防止宽限期间另一请求先注册）
//            if (!oldEnded || inFlightCalls.putIfAbsent(callKey, inFlight) != null) {
//                strategy.sendInFlight(emitter, req);
//                emitter.complete();
//                return emitter;
//            }
        }

        // 反问确认轮：上一轮若在等用户选候选，本轮回复可能是「1/第二个/候选名」
        String clarifiedQuestion = structuredExec ? null : dimensionStateManager.consumeClarification(text);
        if (clarifiedQuestion != null) {
            req.setQuestion(clarifiedQuestion);
            text = clarifiedQuestion;
        }
        // 本轮问题仍含同维度一对多歧义 → 登记 pending，后续短路反问（不启 agent）
        String clarifyPrompt = structuredExec ? null : dimensionStateManager.startClarificationIfAmbiguous(text);

        // 构造用户消息（纯文本内容块）
        Msg userMsg = Msg.builder().role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();

        // 构造运行时上下文：携带 sessionId / userId / lastQuestion 供中间件 / hooks 访问
        RuntimeContext ctx = buildRuntimeContext(conversationId, userId, text);
        ctx.put(ChatRuntimeConfigService.RUNTIME_CONFIG_CTX_KEY, runtimeConfig);
        ctx.put(ChatStreamTimeoutWatchdog.PROFILE_CONTEXT_KEY, ChatStreamTimeoutWatchdog.Profile.NORMAL.name());
        ctx.put(ChatScriptExecResultHook.ENABLED_CTX_KEY,
                runtimeConfig.getBooleanOrDefault(SCRIPT_EXEC_ENABLED, false));
        String requestId = UUID.randomUUID().toString();
        ctx.put(ChatScriptExecResultHook.REQUEST_ID_CTX_KEY, requestId);

        // 工具结果引用开关：仅 /ai/chat 路径开启。ToolResultRefHook 据此把 script_exec
        // 的图表块登记进结果池并替换成 stub（/v2/ai/chat 不设此 key，行为不变）。

        // Trace 监控：创建请求级 TraceSession 并放入 RuntimeContext。
        TraceSession traceCtx = new TraceSession(conversationId, UUID.randomUUID().toString(), userId, "v1_chat", text);
        ctx.put(TraceSession.KEY, traceCtx);

        com.agentscopea2a.v2.middleware.ParentEmitterCarrier parentEmitterCarrier =
                new com.agentscopea2a.v2.middleware.ParentEmitterCarrier();
        ctx.put(com.agentscopea2a.v2.middleware.ParentEmitterCarrier.class, parentEmitterCarrier);


        String episodicUserId = userId != null && !userId.isBlank() ? userId : "anonymous";
        String episodicSessionId = "user:" + episodicUserId + ":" + conversationId;

        // 把 per-request 状态收拢进 StreamContext（参考 v1 流处理模式）
        StreamContext streamCtx = new StreamContext(emitter, req, ctx, userMsg, episodicSessionId, traceCtx, requestId);
        aiChatMonitor.start();

        // 清理逻辑：取消订阅、清理 artifact、持久化 episodic 记忆、移除进行中调用标记
        Runnable cleanup = buildCleanup(streamCtx, callKey, inFlight);

        // 注册 SSE 生命周期回调：三种终止路径都走同一个幂等 cleanup。
        // 注意：onCompletion 不调用 handleStreamSuccess/handleStreamError，
        // 因为 Reactor 的 onComplete/onError 已经分别调用了它们。
        // 如果 onCompletion 再调一次，handleStreamSuccess 会被执行两次，
        // 导致 done 事件重复发送（前端收到"你好你好"的重复输出 bug）。
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            // 兜底路径：正常情况看门狗会先于容器超时（晚 60s）完成处理。走到这里说明
            // 连接已被容器关闭，此时任何 emitter.send 都到不了客户端，只做 trace 标记
            // 和资源清理，不再尝试 send（send 必然抛异常且前端收不到）。
            try {
                if (streamCtx.traceCtx != null) {
                    streamCtx.traceCtx.markTimeout();
                }
            } catch (Exception te) {
                log.warn("Trace markTimeout failed for sessionId={}: {}", streamCtx.conversationId, te.getMessage());
            }
            cleanup.run();
        });
        emitter.onError(e -> {
            if (isEmitterDisconnected(e)) {
                if (streamCtx.traceCtx != null) {
                    streamCtx.traceCtx.markCancelled("CLIENT_DISCONNECTED", "客户端在生成完成前断开连接");
                }
            } else {
                handleStreamError(streamCtx, e, strategy);
            }
            cleanup.run();
        });

        if (iformExec) {
            // iform 直执行：normalizeSubmit（enabled gate + 启用表单校验 + 白名单重过滤 +
            // fixed 注入）→ runDirectExecution 复用 script_exec SSE 渲染通道。
            try {
                if (iformFormConfigService == null) {
                    throw new IllegalStateException("iform 功能未装配");
                }
                var sub = iformFormConfigService.normalizeSubmit(req.getScriptId(), req.getIformParams());
                DirectSkillExecutor.DirectExecutionPlan plan = new DirectSkillExecutor.DirectExecutionPlan(
                        DirectSkillExecutor.DimensionExtraction.empty(),
                        sub.config().title(), req.getScriptId(), sub.params());
                log.info("iform direct-exec via chat (/ai/chat): sessionId={} scriptId={} params={}",
                        conversationId, req.getScriptId(), sub.params().keySet());
                reactor.core.publisher.Mono.fromRunnable(() -> runDirectExecution(streamCtx, strategy, plan, cleanup))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                        .subscribe();
            } catch (Exception e) {
                log.warn("iform direct-exec rejected (/ai/chat): sessionId={} scriptId={}: {}",
                        conversationId, req.getScriptId(), e.getMessage());
                try {
                    strategy.sendError(streamCtx, e);
                } catch (Exception se) {
                    log.warn("发送 iform 直执行错误事件失败: sessionId={}", conversationId);
                }
                emitter.complete();
                cleanup.run();
            }
            return emitter;
        }

        if (qformExec) {
            // qform 问数直执行（2026/12/21 问数方案 §7.2，拍板⑤）。
            // 2026/12/28 方案B：scripts 数组降级为「路由钉」——执行哪几个脚本/顺序仍由表单
            // 拍板，参数组装改走 NL 同源管线（planForScripts），与 V2ChatStreamServiceImpl 同款；
            // 管线判定为空/异常时回退存量前端参数轨（normalizeScriptParams 白名单重过滤）。
            try {
                if (qFormModuleConfigService == null) {
                    throw new IllegalStateException("qform 功能未装配");
                }
                java.util.List<DirectSkillExecutor.DirectExecutionPlan> qformPlans = null;
                boolean pipelineMode = false;
                if (directSkillExecutor != null && qformPipelineParamsEnabled) {
                    DimensionState previousState = ctx.get("dimensionState", DimensionState.class);
                    try {
                        qformPlans = directSkillExecutor.planForScripts(text, userId,
                                req.getScripts().stream()
                                        .map(ChatRequest.ScriptExecPayload::getScriptId).toList(),
                                previousState, conversationId);
                        pipelineMode = qformPlans != null && !qformPlans.isEmpty();
                    } catch (Exception pe) {
                        log.warn("qform pipeline-params planning failed, fallback to legacy params: "
                                + "sessionId={}: {}", conversationId, pe.getMessage());
                        qformPlans = null;
                    }
                }
                if (!pipelineMode) {
                    // 存量轨：前端 buildParams + normalizeScriptParams（挂启用问数模块校验 + 白名单重过滤）
                    qformPlans = new java.util.ArrayList<>();
                    for (ChatRequest.ScriptExecPayload payload : req.getScripts()) {
                        var norm = qFormModuleConfigService.normalizeScriptParams(
                                payload.getScriptId(), payload.getParams());
                        qformPlans.add(new DirectSkillExecutor.DirectExecutionPlan(
                                DirectSkillExecutor.DimensionExtraction.empty(),
                                norm.label(), norm.scriptId(), norm.params()));
                    }
                } else {
                    // 与 NL 短路轨同口径：正式写维度状态（继承/别名/clarifiedPeer 回填）
                    dimensionStateManager.processQuestionInContext(ctx, text);
                }
                log.info("qform direct-exec via chat (/ai/chat): sessionId={} mode={} scripts={}",
                        conversationId, pipelineMode ? "pipeline" : "legacy-params",
                        qformPlans.stream().map(DirectSkillExecutor.DirectExecutionPlan::scriptId).toList());
                final java.util.List<DirectSkillExecutor.DirectExecutionPlan> finalPlans = qformPlans;
                reactor.core.publisher.Mono.fromRunnable(
                                () -> runDirectExecutionMulti(streamCtx, strategy, finalPlans, cleanup))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                        .subscribe();
            } catch (Exception e) {
                log.warn("qform direct-exec rejected (/ai/chat): sessionId={} scripts={}: {}",
                        conversationId,
                        req.getScripts().stream().map(ChatRequest.ScriptExecPayload::getScriptId).toList(),
                        e.getMessage());
                try {
                    strategy.sendError(streamCtx, e);
                } catch (Exception se) {
                    log.warn("发送 qform 直执行错误事件失败: sessionId={}", conversationId);
                }
                emitter.complete();
                cleanup.run();
            }
            return emitter;
        }

        if (clarifyPrompt != null) {
            log.info("Ambiguous alias in question for sessionId={}, short-circuiting with clarify prompt", conversationId);
            strategy.sendText(streamCtx, TextPayload.chunk(clarifyPrompt, true));
            // complete() 在 stream() 返回前调用时 Spring 不会派发 onCompletion → 显式 cleanup
            emitter.complete();
            cleanup.run();
            return emitter;
        }

        // ── Skill 直接执行短路（docs/history/skill-direct-exec-plan.md §6，/ai/chat 同款）──
        // 命中配置了 script_id 的 top-1 skill 时由 Java 直接调 script_exec 脚本;
        // planAll 为空 (未命中/未配置/缺参/权限) 则照常走 LLM 链路。
        if (directSkillExecutor != null) {
            DimensionState previousState = ctx.get("dimensionState", DimensionState.class);
            // §10.4 两段式 (1A-2d): flag ON 时经 DirectRouteSeam 预检+主判定; flag OFF →
            // empty → 既有 planAll 链路逐字节一致 (NG-19)
            java.util.Optional<com.agentscopea2a.v2.router.DirectRouteSeam.Result> routed =
                    directRouteSeam == null
                            ? java.util.Optional.empty()
                            : directRouteSeam.intercept(text, userId, conversationId, previousState);
            java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans;
            boolean agentFallback = false;
            boolean probeThenAgent = false;
            if (routed.isPresent()) {
                plans = routed.get().plans();
                // PROBE_THEN_AGENT (1A-8: 先只读探测再落穿) / AGENT_FALLBACK:
                // 不走原执行循环, 不写维度状态 (WP-1 ISOLATE), 落穿 LLM 链路
                agentFallback = routed.get().verdict()
                        == com.agentscopea2a.v2.router.DirectRouteSeam.Verdict.AGENT;
                probeThenAgent = routed.get().verdict()
                        == com.agentscopea2a.v2.router.DirectRouteSeam.Verdict.PROBE;
            } else {
                plans = directSkillExecutor.planAll(text, userId, previousState, conversationId);
            }
            if (!plans.isEmpty() && !agentFallback && !probeThenAgent) {
                // 正式写维度状态（继承/别名/clarifiedPeer 回填），与 LLM 路径共用;
                // 只有决定短路后才写，回退路径的解析仍由 DimensionStateMiddleware 独立执行
                dimensionStateManager.processQuestionInContext(ctx, text);
                if (plans.size() == 1) {
                    DirectSkillExecutor.DirectExecutionPlan plan = plans.get(0);
                    if (plan.needsAsk()) {
                        // 缺参反问轮 (docs/202610/Skill直接执行缺参反问方案.md): 短路下发反问文本,
                        // 补参 pending 在 DirectSkillExecutor 内; 下一轮回答由 plan() 消费后执行。
                        log.info("Direct skill execution missing-params ask (/ai/chat): sessionId={} skill={} missing={}",
                                conversationId, plan.skillName(), plan.missingAsk());
                        strategy.sendText(streamCtx, TextPayload.chunk(
                                DirectSkillExecutor.askPrompt(plan), true));
                        emitter.complete();
                        cleanup.run();
                        return emitter;
                    }
                    log.info("Direct skill execution short-circuit (/ai/chat): sessionId={} skill={} scriptId={}",
                            conversationId, plan.skillName(), plan.scriptId());
                    Mono.fromRunnable(() -> runDirectExecution(streamCtx, strategy, plan, cleanup))
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
                    return emitter;
                }
                // 多 skill 命中混合轮 (多skill命中全部直接执行方案.md §4.5): /ai/chat 与 /v2/ai/chat
                // 双路径一致 (§5⑤); ask 段末尾反问, 混排契约待前端确认, 开关默认关。
                log.info("Direct skill multi-execution short-circuit (/ai/chat): sessionId={} plans={}",
                        conversationId,
                        plans.stream().map(DirectSkillExecutor.DirectExecutionPlan::skillName).toList());
                Mono.fromRunnable(() -> runDirectExecutionMulti(streamCtx, strategy, plans, cleanup))
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe();
                return emitter;
            }
            if (probeThenAgent) {
                // 1A-8 PROBE_THEN_AGENT (§14/§16/§17.3): 只读探测 → 渲染 (渲染≠请求完成,
                // ISO-7) → 证据暂存 (NG-12) → 落穿 LLM 链路。不写维度状态 (WP-1 ISOLATE)。
                // /ai/chat 协议差异 (PR-7): 无 ActivityFeed 工具事件, 进度走 think 状态行。
                final String probeQuestion = text;
                log.info("Probe-then-agent round (/ai/chat): sessionId={} plans={}",
                        conversationId,
                        plans.stream().map(DirectSkillExecutor.DirectExecutionPlan::skillName).toList());
                Mono.fromRunnable(() -> runProbeThenAgent(streamCtx, strategy,
                                routed.get(), probeQuestion, plans, userMsg, ctx, inFlight, cleanup))
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe();
                return emitter;
            }
        }

        // 反问轮（歧义/缺参）已在上方短路返回；直接执行轮也各自发状态。走到这里才是
        // LLM 流式链路，先发等待状态，避免等待模型首 token 时看起来像卡死。
        // 反问轮必须保持纯一次性文本事件（与 SkillFlowChatRouter.completed 同款，
        // 不发任何 think/done），否则内网前端不渲染反问文本。
        sendVisibleThinkStatus(streamCtx, strategy, "正在调用模型，请稍候...\n");

        // 普通流程先使用 30 分钟档案；真实派单 analyze_data 后由 Hook 把同一个控制器
        // 升级到 60 分钟绝对截止时间。容器超时从一开始就按最长档案创建。
        // 到点时 emitter 尚未 complete、连接仍存活，此刻 send 超时错误
        // 是可达客户端的（这是与容器 async 超时的本质区别--容器超时后响应已销毁，
        // emitter.send 必然失败，前端收不到任何事件）。先发错误、再关连接、最后统一
        // cleanup（幂等）。
        ChatStreamTimeoutWatchdog timeoutWatchdog = new ChatStreamTimeoutWatchdog(
                SSE_TIMEOUT_WATCHDOG,
                requestStartedAtNanos,
                streamTimeouts.normalTimeoutMs(),
                streamTimeouts.analysisTimeoutMs(),
                () -> {
                    if (streamCtx.cleaned.get()) return; // 已正常完成 / 已被其他路径清理
                    ChatStreamTimeoutWatchdog activeWatchdog = streamCtx.timeoutWatchdog.get();
                    String timeoutProfile = activeWatchdog == null
                            ? ChatStreamTimeoutWatchdog.Profile.NORMAL.name()
                            : activeWatchdog.profile().name();
                    long activeTimeoutMs = activeWatchdog == null
                            ? streamTimeouts.normalTimeoutMs()
                            : activeWatchdog.activeTimeoutMs();
                    log.warn("SSE watchdog timeout for sessionId={} profile={}", conversationId, timeoutProfile);
                    //发送失败结果
                    recordMonitorStreamTimeout(streamCtx, new TimeoutException("/ai/chat stream watchdog timeout"));
                    // 1. Trace 状态标记 TIMEOUT（在 cleanup 的 assemble 之前）
                    try {
                        if (streamCtx.traceCtx != null) {
                            streamCtx.traceCtx.markTimeout();
                        }
                    } catch (Exception te) {
                        log.warn("Trace markTimeout failed for sessionId={}: {}", streamCtx.conversationId, te.getMessage());
                    }
                    // 2. 先取消订阅，停止继续消耗 LLM token（dispose 是取消，不会触发 onError 回调）
                    Disposable d = streamCtx.subscription.get();
                    if (d != null && !d.isDisposed()) {
                        d.dispose();
                        log.info("v2 stream cancelled for sessionId={} (watchdog timeout)", streamCtx.conversationId);
                    }
                    // 3. 连接仍存活，发送超时错误事件（含"已执行"补发，保证与"执行中"成对）
                    try {
                        if (streamCtx.hasSentExecuting.get()) {
                            strategy.sendThink(streamCtx, ThinkPayload.done(AGENT_RETURN_NAME));
                        }
                        strategy.sendError(streamCtx, new RuntimeException(
                                "流程超时：本次对话处理时间过长（已等待 " + (activeTimeoutMs / 60_000) + " 分钟），会话已自动结束。"
                                        + "请稍后重试，或尝试精简问题以缩短处理时间。"));
                    } catch (Exception e) {
                        log.warn("发送超时错误失败: sessionId={}", streamCtx.conversationId, e);
                    }
                    // 4. 关闭 emitter 并统一清理（saveAnswerIntoDB / trace 落库等照常执行）
                    try {
                        streamCtx.emitter.complete();
                    } catch (Exception e) {
                        log.warn("emitter.complete() 失败: sessionId={}", streamCtx.conversationId, e);
                    }
                    clearProbeEvidence(streamCtx);
                    cleanup.run();
                });
        streamCtx.timeoutWatchdog.set(timeoutWatchdog);
        ctx.put(ChatStreamTimeoutWatchdog.RUNTIME_CONTEXT_KEY, timeoutWatchdog);
        timeoutWatchdog.scheduleNormal();

        // 在 boundedElastic 调度器上异步启动流式订阅，避免阻塞 Servlet 容器线程
        launchAgentStream(streamCtx, strategy, userMsg, ctx, inFlight, cleanup);

        return emitter;
    }

    /**
     * Agent 链路启动体（1A-8 从 stream() 提取，直执落穿与 Probe-then-Agent 轮共用）：
     * boundedElastic 上触发 runner 事件流订阅（monitorTermination 挂 cleanup），
     * 句柄写入 streamCtx/inFlight。
     */
    private void launchAgentStream(StreamContext streamCtx, ResponseStrategy strategy,
                                   Msg userMsg, RuntimeContext ctx, InFlightCall inFlight,
                                   Runnable cleanup) {
        Mono.fromRunnable(() -> {
            try {
                // 核心：触发 Agent 流式事件流（文本增量、工具调用、最终结果等事件）
                // 事件类型基类为 io.agentscope.core.event.AgentEvent
                Flux<AgentEvent> eventFlux = monitorTermination(
                        runner.streamEvents(List.of(userMsg), ctx), cleanup);

                // 订阅事件流：onNext 处理每个事件，onError 处理异常，onComplete 处理结束
                // 参考 v1 流处理模式：processChunk 处理增量，handleStreamError/Success 处理终止
                Disposable d = eventFlux.subscribe(
                        event -> processChunk(event, streamCtx, strategy),
                        error -> handleStreamError(streamCtx, error, strategy),
                        () -> handleStreamSuccess(streamCtx, strategy));
                // 保存订阅句柄，供 cleanup 取消和 interrupt 端点强制中断使用
                streamCtx.subscription.set(d);

                // 同步暴露给 interrupt 端点：超时可强制 dispose
                inFlight.subscription().set(d);
            } catch (Exception e) {
                log.error("v2 stream failed for sessionId={}", streamCtx.conversationId, e);
                handleStreamError(streamCtx, e, strategy);
            }
        }).subscribeOn(Schedulers.boundedElastic()).subscribe();
    }

    /**
     * Probe-then-Agent 轮（1A-8，§14/§16/§17.3，/ai/chat 同款）：boundedElastic 上先跑
     * 只读探测，按 PR-1 渲染探测结果（fenced stdout 并入答案；有数据段以 text finish=false
     * 非终态即时下发，Vue 追加渲染——内网慢模型用户提前有数据）、PR-2 渲染失败段
     * （Agent 继续），证据束暂存供 EvidenceInjectionHook 注入（NG-12），最后落穿
     * Agent 链路。渲染 ≠ 请求完成（ISO-7）：不 complete emitter，不发 text 终态
     * finish=true（最终答案由 handleStreamSuccess 一次性下发）。不写维度状态（ISOLATE）。
     */
    private void runProbeThenAgent(StreamContext ctx, ResponseStrategy strategy,
                                   com.agentscopea2a.v2.router.DirectRouteSeam.Result routed,
                                   String question,
                                   java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans,
                                   Msg userMsg, RuntimeContext runtimeCtx, InFlightCall inFlight,
                                   Runnable cleanup) {
        try {
            ctx.hasSentExecuting.set(true);
            // 脚本开始前实时发「已匹配技能…」进度行（2026/12/01 内网反馈: 长脚本执行期间
            // 前端要有与直接执行轮同款的第一时间提示）
            com.agentscopea2a.v2.probe.DirectProbeExecutor.ProbeProgressListener progress =
                    (skillName, scriptId) -> sendVisibleThinkStatus(ctx, strategy,
                            "已匹配技能「" + skillName + "」，直接执行脚本 " + scriptId + "…\n");
            com.agentscopea2a.v2.probe.ProbeOutcome outcome = directProbeExecutor == null
                    ? new com.agentscopea2a.v2.probe.ProbeOutcome(
                            com.agentscopea2a.v2.probe.ProbeState.PROBE_NO_DIRECT_PLAN,
                            java.util.List.of(), false)
                    : directProbeExecutor.probe(plans, progress);
            for (com.agentscopea2a.v2.probe.ProbeInvocationResult r : outcome.results()) {
                boolean hasData = r.hasData();
                sendVisibleThinkStatus(ctx, strategy, probeCompletionLine(r));
                String segment = hasData
                        ? fenceStdout(r.stdout())
                        : "探测执行未返回数据（" + r.status()
                                + (r.error() == null ? "" : "：" + r.error())
                                + "），将由分析智能体继续处理。\n";
                String title = probeSegmentTitle(ctx.answerContent.length() > 0);
                ctx.answerContent.append(title).append(segment);
                if (hasData) {
                    // 内网前端 think 事件必须成对出现，未闭合的 think 会吞掉后续内容：
                    // 探测结果 text 下发前先闭合上面的"探测完成"think（2026/11/30 内网实证）
                    strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
                    // Vue 端 text finish=false 是追加语义（pending 保持）: 探测结果即时下发，
                    // 内网慢模型场景用户提前有数据; Agent 终文由 AgentResultEvent 重置
                    // answerContent 后随终态追加, 不重复。
                    strategy.sendText(ctx, TextPayload.chunk(title + segment, false));
                }
            }
            stashProbeEvidence(ctx, routed == null ? null : routed.decision(), question, outcome, plans);
            // 满足度判定终局化（docs/202612/残留门Probe满足度判定终局化方案.md §4/§5）：
            // 仅 PROBE_SUCCESS 触发；SATISFIED 复用直执收尾直接终局不落 Agent（J-1，
            // 不 recordResult，ISO-1/ISO-5 维持）；PARTIAL 注入未覆盖指标清单让 Agent
            // 仅补缺口（指令层收窄）；UNSURE/判定缺失落现状。
            if (probeSatisfactionJudge != null
                    && outcome.state() == com.agentscopea2a.v2.probe.ProbeState.PROBE_SUCCESS) {
                com.agentscopea2a.v2.probe.JudgeResult judge = probeSatisfactionJudge.judge(
                        question, outcome, routed == null ? null : routed.decision(), plans);
                if (judge.verdict() == com.agentscopea2a.v2.probe.JudgeVerdict.SATISFIED) {
                    finalizeProbeSatisfied(ctx, strategy);
                    return;
                }
                restashProbeEvidenceWithJudge(ctx, routed == null ? null : routed.decision(),
                        question, outcome, plans, judge);
            }
            sendVisibleThinkStatus(ctx, strategy,
                    "以上为只读探测结果，接下来交给分析智能体补充完整结论…\n");
        } catch (Exception e) {
            // PR-2/ISO-8: Probe 失败不阻断 Agent 链路, 降级为纯 Agent 轮
            log.error("Probe round failed, degrading to pure agent: sessionId={}",
                    ctx.conversationId, e);
        }
        try {
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
        } catch (Exception e) {
            log.warn("Probe think-done 发送失败: sessionId={}", ctx.conversationId, e);
        }
        launchAgentStream(ctx, strategy, userMsg, runtimeCtx, inFlight, cleanup);
    }

    /**
     * SATISFIED 终局收尾（方案 §5.1，与 V2ChatStreamServiceImpl 同款语义）：
     * think done → done 终态事件（resultAll = 探测段全文，前端整段替换）→ trace 成功
     * → emitter.complete()（onCompletion 触发幂等 cleanup，clearProbeEvidence 走既有
     * 单轮生命周期）。不 recordResult（§3.3 拍板，ISO-1/ISO-5 维持）。
     */
    private void finalizeProbeSatisfied(StreamContext ctx, ResponseStrategy strategy) {
        try {
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            strategy.sendText(ctx, TextPayload.chunk(
                    ctx.answerContent.toString().stripLeading(), true));
            if (ctx.traceCtx != null) {
                ctx.traceCtx.markSuccess();
            }
        } catch (Exception e) {
            log.error("Probe satisfied finalization send failed: sessionId={}", ctx.conversationId, e);
        } finally {
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
        }
    }

    /** 判定完成后回写证据束（PARTIAL/UNSURE 落 Agent 时 EvidenceInjectionHook 读到判定段）。 */
    private void restashProbeEvidenceWithJudge(StreamContext ctx,
                                               com.agentscopea2a.v2.router.RouterDecision decision,
                                               String question,
                                               com.agentscopea2a.v2.probe.ProbeOutcome outcome,
                                               java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans,
                                               com.agentscopea2a.v2.probe.JudgeResult judge) {
        if (probeEvidenceStore == null) {
            return;
        }
        try {
            com.agentscopea2a.v2.probe.ProbeEvidenceBundle bundle =
                    com.agentscopea2a.v2.probe.ProbeEvidenceMapper.toBundle(outcome, question,
                            ctx.conversationId, DirectSkillExecutor.PlanOrigin.NEW_REQUEST, plans);
            probeEvidenceStore.put(ctx.userId, ctx.conversationId,
                    com.agentscopea2a.v2.probe.AgentFallbackContext.of(decision, bundle, plans)
                            .withJudge(judge));
        } catch (Exception e) {
            log.warn("Probe 判定回写失败 (降级为无判定段注入, 不阻塞): sessionId={}",
                    ctx.conversationId, e);
        }
    }

    private static String probeSegmentTitle(boolean needSeparator) {
        return (needSeparator ? "\n\n" : "") + "【探测结果】\n";
    }

    /** 探测单脚本完成行（与直接执行轮同款文案；按六态区分，SKIPPED 维持旧口径）。 */
    private static String probeCompletionLine(com.agentscopea2a.v2.probe.ProbeInvocationResult r) {
        String status = r.status();
        if (com.agentscopea2a.v2.probe.ProbeInvocationResult.EXECUTED.equals(status)) {
            return "工具执行完成：script_exec\n";
        }
        if (com.agentscopea2a.v2.probe.ProbeInvocationResult.FAILED.equals(status)) {
            return "工具执行失败：script_exec\n";
        }
        if (com.agentscopea2a.v2.probe.ProbeInvocationResult.TIMEOUT.equals(status)) {
            return "探测超时：script_exec\n";
        }
        return "探测未返回数据：script_exec\n";
    }

    /** 证据束暂存（1A-6/1A-8）：AgentFallbackContext 八项输入 → ProbeEvidenceStore，轮末清理。 */
    private void stashProbeEvidence(StreamContext ctx,
                                    com.agentscopea2a.v2.router.RouterDecision decision,
                                    String question,
                                    com.agentscopea2a.v2.probe.ProbeOutcome outcome,
                                    java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans) {
        if (probeEvidenceStore == null) {
            return;
        }
        try {
            com.agentscopea2a.v2.probe.ProbeEvidenceBundle bundle =
                    com.agentscopea2a.v2.probe.ProbeEvidenceMapper.toBundle(outcome, question,
                            ctx.conversationId, DirectSkillExecutor.PlanOrigin.NEW_REQUEST, plans);
            probeEvidenceStore.put(ctx.userId, ctx.conversationId,
                    com.agentscopea2a.v2.probe.AgentFallbackContext.of(decision, bundle, plans));
        } catch (Exception e) {
            log.warn("Probe 证据暂存失败 (降级为纯 Agent, 不阻塞): sessionId={}", ctx.conversationId, e);
        }
    }

    /** 1A-8: Probe 证据单轮生命周期, 轮末清理 (TTL 10min 兜底; 非 Probe 轮无 put, no-op)。 */
    private void clearProbeEvidence(StreamContext ctx) {
        try {
            if (probeEvidenceStore != null) {
                probeEvidenceStore.clear(ctx.userId, ctx.conversationId);
            }
        } catch (Exception e) {
            log.warn("Probe evidence clear failed: sessionId={}", ctx.conversationId, e);
        }
    }

    // ── Event handling ──────────────────────────────────────────────────────

    /**
     * 直接执行短路轮（docs/history/skill-direct-exec-plan.md §6，与 V2ChatStreamServiceImpl 同款）：
     * boundedElastic 上直接调 script_exec 脚本并回发结果，不启 agent（零 token）。
     * 成功 → done(stdout，前端按 markdown 渲染表格/下载链接)；失败（非 0 退出/超时/拒绝）→
     * 直接报错，不回退 LLM（拍板口径）。cleanup 显式执行（同歧义短路轮的 complete-before-return 问题）。
     * 与 v2 的差异：/ai/chat 前端协议无 ActivityFeed 事件，进度用 think 状态行；
     * 无 ToolCallCollector，失败进 /ai/chat 失败监控。
     */
    private void runDirectExecution(StreamContext ctx, ResponseStrategy strategy,
                                    DirectSkillExecutor.DirectExecutionPlan plan, Runnable cleanup) {
        AtomicBoolean success = new AtomicBoolean(false);
        try {
            ctx.hasSentExecuting.set(true);
            sendVisibleThinkStatus(ctx, strategy,
                    "已匹配技能「" + plan.skillName() + "」，直接执行脚本 " + plan.scriptId() + "…\n");

            ScriptExecTool.ScriptExecution execution =
                    scriptExecTool.executeStructured(plan.scriptId(), plan.params());
            String stdout = ScriptExecOutputExtractor.extractStdout(execution.fullText());
            sendVisibleThinkStatus(ctx, strategy, execution.success()
                    ? "工具执行完成：script_exec\n" : "工具执行失败：script_exec\n");

            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            if (execution.success()) {
                success.set(true);
                // 快照回填 stdout 摘要 (followup 方案 §3.1): 追问轮 hint 块的 result 数据源
                if (directSkillExecutor != null) {
                    directSkillExecutor.recordResult(ctx.userId, ctx.conversationId, stdout);
                }
                ctx.answerContent.append(stdout);
                strategy.sendText(ctx, TextPayload.chunk(stdout, true));
            } else {
                // 拍板: 脚本失败（非 0 退出/超时/拒绝/脚本不存在）直接报错给用户, 不回退 LLM
                IllegalStateException failure = new IllegalStateException("脚本 " + plan.scriptId()
                        + " 执行失败 (exit=" + execution.exitCode()
                        + ")，请核对脚本配置或联系管理员处理。");
                recordMonitorFailure(ctx, failure);
                strategy.sendError(ctx, failure);
            }
        } catch (Exception e) {
            log.error("Direct skill execution failed: sessionId={} scriptId={}",
                    ctx.conversationId, plan.scriptId(), e);
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            try {
                recordMonitorFailure(ctx, e);
                strategy.sendError(ctx, e);
            } catch (Exception se) {
                log.warn("发送直接执行错误事件失败: sessionId={}", ctx.conversationId, se);
            }
        } finally {
            try {
                if (ctx.traceCtx != null) {
                    if (success.get()) {
                        ctx.traceCtx.markSuccess();
                    } else {
                        ctx.traceCtx.markError("direct script_exec failed: " + plan.scriptId());
                    }
                }
            } catch (Exception te) {
                log.warn("Trace mark failed for direct execution, sessionId={}: {}",
                        ctx.conversationId, te.getMessage());
            }
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
            cleanup.run();
        }
    }

    /**
     * 多 skill 命中混合执行轮 (多skill命中全部直接执行方案.md §4.5, 拍板②③⑤, /ai/chat 同款):
     * 按提及序串行执行 exec plan; 单脚本失败发报错文案继续下一个 (不中断、不回退 LLM);
     * 反问文本并入完整答案 (拍板①方案B); 每段 stdout 前插入空行+【short_summary】标题行、
     * HTML 文档逐个包 ```html 围栏 (统一输出方案.md 方案A); recordResult skill-aware 回填。
     * 终态事件整轮只发一次: 循环内逐段 sendText(…, true) 的 finish=true 会令前端提前
     * break 丢弃后续进度; 事件时序 N×(think 状态行) → think done → 1×text(全文)。
     * 与 v2 的差异：无 ActivityFeed 事件，进度用 think 状态行；失败进 /ai/chat 失败监控。
     */
    private void runDirectExecutionMulti(StreamContext ctx, ResponseStrategy strategy,
                                         java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans,
                                         Runnable cleanup) {
        boolean anySuccess = false;
        boolean anyFailure = false;
        try {
            ctx.hasSentExecuting.set(true);
            for (DirectSkillExecutor.DirectExecutionPlan plan : plans) {
                if (plan.needsAsk()) {
                    continue;
                }
                try {
                    sendVisibleThinkStatus(ctx, strategy,
                            "已匹配技能「" + plan.skillName() + "」，直接执行脚本 " + plan.scriptId() + "…\n");
                    ScriptExecTool.ScriptExecution execution =
                            scriptExecTool.executeStructured(plan.scriptId(), plan.params());
                    String stdout = ScriptExecOutputExtractor.extractStdout(execution.fullText());
                    sendVisibleThinkStatus(ctx, strategy, execution.success()
                            ? "工具执行完成：script_exec\n" : "工具执行失败：script_exec\n");
                    if (execution.success()) {
                        anySuccess = true;
                        if (directSkillExecutor != null) {
                            directSkillExecutor.recordResult(ctx.userId, ctx.conversationId,
                                    plan.skillName(), stdout);
                        }
                        ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(fenceStdout(stdout));
                    } else {
                        // 拍板②: 单脚本失败不中断, 报错文案继续下一个
                        anyFailure = true;
                        String message = "脚本 " + plan.scriptId() + " 执行失败 (exit=" + execution.exitCode()
                                + ")，请核对脚本配置或联系管理员处理。";
                        recordMonitorFailure(ctx, new IllegalStateException(message));
                        ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(message).append('\n');
                    }
                } catch (Exception e) {
                    anyFailure = true;
                    log.error("Direct skill multi-execution failed: sessionId={} scriptId={}",
                            ctx.conversationId, plan.scriptId(), e);
                    recordMonitorFailure(ctx, e);
                    String message = "脚本 " + plan.scriptId() + " 执行失败，请核对脚本配置或联系管理员处理。\n";
                    ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(message);
                }
            }
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            // 混排轮末尾反问 (拍板①方案B): 并入完整答案, 随终态一次下发
            for (DirectSkillExecutor.DirectExecutionPlan plan : plans) {
                if (plan.needsAsk()) {
                    ctx.answerContent.append("\n\n").append(DirectSkillExecutor.askPrompt(plan));
                }
            }
            // 整轮唯一一次终态事件
            strategy.sendText(ctx, TextPayload.chunk(ctx.answerContent.toString().stripLeading(), true));
        } finally {
            try {
                if (ctx.traceCtx != null) {
                    if (anyFailure) {
                        ctx.traceCtx.markError("direct script_exec multi-exec partial failure");
                    } else {
                        ctx.traceCtx.markSuccess();
                    }
                }
            } catch (Exception te) {
                log.warn("Trace mark failed for direct multi-execution, sessionId={}: {}",
                        ctx.conversationId, te.getMessage());
            }
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
            cleanup.run();
        }
    }

    /** 混排轮 stdout 段分隔 (拍板③): 后续段前加 <br><br> 与上一块分隔 (内网前端换行/###不生效, <br>生效), 首段不加。 */
    private static String multiSegmentTitle(DirectSkillExecutor.DirectExecutionPlan plan, boolean needSeparator) {
        String title = plan.displayTitle() == null || plan.displayTitle().isBlank()
                ? plan.skillName() : plan.displayTitle();
        return (needSeparator ? "<br><br>" : "") + title + "\n";
    }

    /** stdout 中的完整 HTML 文档 (对齐 HtmlReportRenderer COMPLETE_HTML_START / 下载链接文档形态)。 */
    private static final java.util.regex.Pattern COMPLETE_HTML_DOC = java.util.regex.Pattern.compile(
            "<!doctype\\s+html\\b[^>]*>[\\s\\S]*?</html\\s*>|<html\\b[^>]*>[\\s\\S]*?</html\\s*>",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 方案A 段围栏: stdout 里的每个完整 HTML 文档各自包 ```html 围栏 (pm→独立沙箱 iframe,
     * Vue/内网→inline v-html); 文档之间的纯文本 (下载块 📥 前缀/失败文案/plain stdout)
     * 保持 markdown 原样。已含 ``` 的输出原样返回, 避免嵌套围栏。
     */
    private static String fenceStdout(String stdout) {
        if (stdout == null || stdout.isBlank() || stdout.contains("```")) {
            return stdout;
        }
        java.util.regex.Matcher m = COMPLETE_HTML_DOC.matcher(stdout);
        if (!m.find()) {
            return stdout;
        }
        StringBuilder sb = new StringBuilder();
        int last = 0;
        m.reset();
        while (m.find()) {
            String between = stdout.substring(last, m.start()).strip();
            if (!between.isEmpty()) {
                sb.append(between).append('\n');
            }
//            sb.append("\n```html\n").append(m.group()).append("\n```\n");
            sb.append(m.group()).append("\n");
            last = m.end();
        }
        String tail = stdout.substring(last).strip();
        if (!tail.isEmpty()) {
            sb.append(tail);
        }
        return sb.toString();
    }

    /**
     * 处理单个流式事件（参考 v1 processChunk 模式）。
     *
     * <p>业务逻辑（与 v1 语义对齐，仅事件类型不同）：
     * <ul>
     *   <li>{@link AgentResultEvent} 是终止事件：提取最终文本累积到 {@link StreamContext#answerContent}，
     *       不立即发送，最终结果在 {@link #handleStreamSuccess} 中分片输出
     *   <li>{@link TextBlockDeltaEvent} 是流式 token：视为"思考"，累积到
     *       {@link StreamContext#thinkContent} 并通过 {@code sendThink}（action="执行中"）即时发送
     *   <li>{@link TextBlockStartEvent} 标记文本块开始：发送"执行中"标记
     *   <li>{@link TextBlockEndEvent} 标记文本块结束：发送"已执行"标记
     * </ul>
     * thinkContent 拼接所有思考内容，answerContent 拼接最终结果内容，用于最终落库。
     * 异常时调用 {@link #handleStreamError} 保证"执行中/已执行"成对和 emitter 正确关闭。
     */
    private void processChunk(AgentEvent event, StreamContext ctx, ResponseStrategy strategy) {
        try {
            // Trace 监控：仅采集 ModelCallEndEvent 的 token 用量。
            // 内容（LLM 输入/思考/输出、工具入参/返回）由 AiChatRestToolCallTrackingToDbHook 采集 Hook 事件承载，
            // 此处不再无差别收集 AgentEvent delta 流。try-catch + log.warn 保证 trace 失败不影响主链路。
            try {
                if (ctx.traceCtx != null && event instanceof ModelCallEndEvent mce) {
                    ctx.traceCtx.recordUsage(mce);
                }
            } catch (Exception te) {
                log.warn("TraceSession recordUsage failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
            }
            // AgentResultEvent 是终止事件：最终结果累积到 answerContent，不立即发送
            if (event instanceof AgentResultEvent) {
                String text = extractText(((AgentResultEvent) event).getResult());
                if (StringUtils.isNotBlank(text)) {
                    ctx.answerContent.setLength(0);
                    ctx.answerContent.append(text);
                }
                return;
            }

            // 工具生命周期事件不写入 thinkContent，只作为前端即时状态提示。
            if (event instanceof ModelCallStartEvent) {
                // 多轮模型调用：首轮提示已在 stream() 开头发出，此处只补第 2 轮及以后的状态，
                // 让用户在"工具执行完成"后知道模型又被调用了一次。
                if (ctx.modelCallCount.incrementAndGet() > 1) {
                    sendVisibleThinkStatus(ctx, strategy, "正在调用模型，请稍候...\n");
                }
            }
            if (event instanceof ToolCallStartEvent toolStart) {
                String toolName = toolStart.getToolCallName();
                sendVisibleThinkStatus(ctx, strategy, "正在调用工具：" + toolName + "..." + "\n");
            } else if (event instanceof ToolResultEndEvent toolEnd) {
                String toolName = toolEnd.getToolCallName();
                sendVisibleThinkStatus(ctx, strategy, "工具执行完成：" + toolName + "\n");
            }

            // 从流式增量事件中提取文本 chunk
            String chunk = null;
            if (event instanceof TextBlockDeltaEvent delta) {
                chunk = delta.getDelta();
            }else if (event instanceof ThinkingBlockDeltaEvent delta){
                chunk = delta.getDelta();
            }
            // TextBlockStartEvent 是标记性事件 - 不携带文本内容，直接跳过

            // 没有 chunk 或 chunk 为空，直接返回（不发送 SSE）
            if (StringUtils.isBlank(chunk)) return;

            // 其他所有输出都视为思考，累积并发送"执行中"
            ctx.thinkContent.append(chunk);
            ctx.hasSentExecuting.set(true);
            strategy.sendThink(ctx, ThinkPayload.progress(chunk));
            ctx.hasSentVisibleThink.set(true);

        } catch (Exception e) {
            // 仅在确实发送过"执行中"时才补发"已执行"，保证成对
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            log.error("处理流式事件失败: sessionId={}", ctx.conversationId, e);
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    /** 发送仅供前端展示的运行状态，不追加到持久化的 thinkContent。 */
    private void sendVisibleThinkStatus(StreamContext ctx, ResponseStrategy strategy, String status) {
        if (StringUtils.isBlank(status)) return;
        String content = ctx.hasSentVisibleThink.get() ? "\n" + status : status;
        strategy.sendThink(ctx, ThinkPayload.progress(content));
        ctx.hasSentVisibleThink.set(true);
    }


    /**
     * 统一处理流式异常（参考 v1 handleStreamError 模式）。
     *
     * <p>补发"已执行"（若发送过"执行中"）、发送 error 事件、完成 emitter。
     * cleanup 由 SSE 生命周期回调触发。
     *
     * <p>Bug B 修复（cleanup 时序）：当响应文本已流给客户端（answerContent 非空）且异常是
     * cleanup 阶段误抛的 {@link SandboxException} 时，改为发 done 事件并正常 complete，
     * 避免 HTTP 500。其他错误（streaming 中途真异常、空响应）仍走 error 路径。
     */
    private void handleStreamError(StreamContext ctx, Throwable error, ResponseStrategy strategy) {
        clearProbeEvidence(ctx);
        if (isClientDisconnected(error)) {
            log.info("Client disconnected before stream completion: sessionId={}", ctx.conversationId);
            try {
                if (ctx.traceCtx != null) {
                    ctx.traceCtx.markCancelled("CLIENT_DISCONNECTED", "客户端在生成完成前断开连接");
                }
            } catch (Exception te) {
                log.warn("Trace markCancelled failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
            }
            try {
                ctx.emitter.complete();
            } catch (Exception ignored) {
                // The connection is already gone; completion only triggers idempotent cleanup.
            }
            return;
        }
        log.error("处理流式异常: sessionId={}", ctx.conversationId, error);
        // /ai/chat 真实执行失败才进入失败监控；客户端断连已在上方识别并提前返回，
        // 避免刷新/关闭页面触发告警通知。此调用只记录监控，不负责修改 trace 状态。
        recordMonitorFailure(ctx, error);
        // Trace 状态标记：标记 ERROR（在 cleanup 的 assemble 之前调用，设计 5.2）。
        try {
            if (ctx.traceCtx != null) {
                ctx.traceCtx.markError(error == null ? "unknown error" : error.getMessage());
            }
        } catch (Exception te) {
            log.warn("Trace markError failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
        }
        // Bug B：cleanup 阶段误抛的 sandbox 异常，已有最终结果，按成功收尾
        if (ctx.answerContent.length() > 0 && error instanceof SandboxException) {
            log.warn("Cleanup-phase SandboxException suppressed for sessionId={}; sending done instead of error",
                    ctx.conversationId);
            handleStreamSuccess(ctx, strategy);
            return;
        }
        try {
            // 仅在确实发送过"执行中"时才补发"已执行"，保证成对
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            strategy.sendError(ctx, error);
        } catch (Exception e) {
            log.warn("发送错误结果失败: sessionId={}", ctx.conversationId, e);
        } finally {
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
        }
    }

    /**
     * 统一处理流式成功（参考 v1 handleStreamSuccess 模式）。
     *
     * <p>先发"已执行"（若发送过"执行中"），再把最终结果 answerContent 分片输出为 text 事件，
     * 最后完成 emitter。cleanup 由 SSE 生命周期回调触发。
     */
    private void handleStreamSuccess(StreamContext ctx, ResponseStrategy strategy) {
        log.info("[COMPLETE] Request finished: conversationId={} thinkLen={} answerLen={}",
                ctx.conversationId, ctx.thinkContent.length(), ctx.answerContent.length());
        clearProbeEvidence(ctx);
        try {
            // 仅在确实发送过"执行中"时才发送"已执行"，保证成对
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done(AGENT_RETURN_NAME));
            }
            // 流式输出最终结果：每 5 个字符一片
            String finalAnswer = ctx.answerContent.toString();
            // 仅展开本请求的 refs，历史会话残留的 marker 不得串入当前轮。
            // 即使模型未输出 marker，本轮 HTML/ECharts 也会在末尾补齐。
            List<String> currentRefs = toolResultRegistry.getRequestRefs(ctx.requestId);
            finalAnswer = toolResultRegistry.resolveAndAppendCurrentResults(finalAnswer, currentRefs);
            // 保存与前端展示相同的最终答案，刷新历史时也能看到本轮图表。
            ctx.answerContent.setLength(0);
            ctx.answerContent.append(finalAnswer == null ? "" : finalAnswer);
            // 回答末尾追加管理后台地址(md)。配置留空则不追加。
            // 管理后台地址仍只作用于 SSE 下发，不写入问答库。
//            if (StringUtils.isNotBlank(managementUrl)) {
//                String notice = "\n\n---\n管理后台页面：[点击进入](" + managementUrl + ")";
//                finalAnswer = StringUtils.isBlank(finalAnswer) ? notice : finalAnswer + notice;
//            }

            if (StringUtils.isNotBlank(finalAnswer)) {
                int len = finalAnswer.length();
                int pos = 0;
                while (pos < len) {
                    int end = Math.min(pos + 5, len);
                    String chunk = finalAnswer.substring(pos, end);
                    boolean isLast = (end == len);
                    strategy.sendText(ctx, TextPayload.chunk(chunk, isLast));
                    pos = end;
                }
            } else {
                // AgentResultEvent may be terminal while carrying no text (for example when
                // the model returns an empty completion). Never close the SSE stream silently:
                // the client needs a terminal error frame to stop its loading state and expose
                // a useful retryable failure.
                log.warn("Empty agent completion: sessionId={} thinkLen={} refs={}",
                        ctx.conversationId, ctx.thinkContent.length(), currentRefs.size());
                IllegalStateException emptyCompletion = new IllegalStateException(EMPTY_MODEL_COMPLETION_MESSAGE);
                // 模型正常结束但未返回任何内容，属于可重试的业务失败，需要进入 /ai/chat 失败监控。
                recordMonitorFailure(ctx, emptyCompletion);
                strategy.sendError(ctx, emptyCompletion);
            }
        } catch (Exception e) {
            log.warn("发送最终结果失败: sessionId={}", ctx.conversationId, e);
            // 最终结果组装或发送失败时补记监控；monitorRecorded 保证同一请求只记录一次。
            recordMonitorFailure(ctx, e);
        } finally {
            // Trace 状态标记：标记 SUCCESS（在 cleanup 的 assemble 之前调用，设计 5.2）。
            // markSuccess 仅在 RUNNING 时生效，已为终态（ERROR/TIMEOUT）时不覆盖。
            try {
                recordMonitorSuccess(ctx);
                if (ctx.traceCtx != null) {
                    ctx.traceCtx.markSuccess();
                }
            } catch (Exception te) {
                log.warn("Trace markSuccess failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
            }
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
        }
    }

    //成功不发送
    private void recordMonitorSuccess(StreamContext ctx) {
//        if (ctx.monitorRecorded.compareAndSet(false, true)) {
//            aiChatMonitor.success(ctx.monitorStartedAtNanos);
//        }
    }

    // /ai/chat 失败监控入口：负责耗时统计和失败告警，不负责 trace ERROR/CANCELLED 状态流转。
    private void recordMonitorFailure(StreamContext ctx, Throwable error) {
        // 多个异常路径可能依次到达这里，CAS 防止同一请求重复计数、重复发送告警。
        if (ctx.monitorRecorded.compareAndSet(false, true)) {
            aiChatMonitor.failure(ctx.monitorStartedAtNanos, ctx.conversationId, ctx.userId, error);
        }
    }

    //流超时
    private void recordMonitorStreamTimeout(StreamContext ctx, Throwable error) {
        if (ctx.monitorRecorded.compareAndSet(false, true)) {
            aiChatMonitor.streamTimeout(ctx.monitorStartedAtNanos, ctx.conversationId, ctx.userId, error);
        }
    }

    private static List<String> currentChatToolResultRefs(RuntimeContext runtimeCtx) {
        Object refs = runtimeCtx.get(ChatScriptExecResultHook.REFERENCES_CTX_KEY);
        if (!(refs instanceof List<?> values)) return List.of();
        return values.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    /**
     * 发送 SSE 数据的包装方法（参考 v1 safeSend 模式）：
     * 把 IOException 转为 RuntimeException，避免在每个发送点重复 try/catch。
     */
    private void safeSend(SseEmitter emitter, Object data, MediaType mediaType) {
        try {
            emitter.send(data, mediaType);
        } catch (IOException e) {
            throw new ClientDisconnectedException(e);
        }
    }

    static boolean isClientDisconnected(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ClientDisconnectedException) return true;
            current = current.getCause();
        }
        return false;
    }

    //判断是不是中断链接
    static boolean isEmitterDisconnected(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ClientDisconnectedException) return true;
            String className = current.getClass().getName();
            if (className.endsWith("ClientAbortException")
                    || className.endsWith("AsyncRequestNotUsableException")
                    || className.endsWith("EofException")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase();
                if (normalized.contains("broken pipe")
                        || normalized.contains("connection reset")
                        || normalized.contains("connection aborted")
                        || message.contains("中止了一个已建立的连接")
                        || message.contains("远程主机强迫关闭")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    static final class ClientDisconnectedException extends RuntimeException {
        ClientDisconnectedException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /**
     * 监听 Reactor 流的全部终止信号，包括客户端断开后产生的 CANCEL。
     * cleanup 本身具有幂等保护，可与 SseEmitter 生命周期回调安全并存。
     */
    static <T> Flux<T> monitorTermination(Flux<T> flux, Runnable cleanup) {
        return flux.doFinally(signalType -> cleanup.run());
    }

    /**
     * 构造 cleanup 逻辑：取消订阅、清理 artifact、持久化 episodic 记忆、移除进行中调用标记。
     * 幂等执行（CAS 保证只执行一次）。
     */
    private Runnable buildCleanup(StreamContext ctx, String callKey, InFlightCall inFlight) {
        return () -> {
            // CAS 保证幂等：只执行一次
            if (!ctx.cleaned.compareAndSet(false, true)) return;
            toolResultRegistry.clearRequestRefs(ctx.requestId);
            // 0. 取消超时看门狗（正常完成时无需触发；watchdog 自身调用 cleanup 时 cancel 是无害的空操作）
            ChatStreamTimeoutWatchdog timeoutWatchdog = ctx.timeoutWatchdog.get();
            if (timeoutWatchdog != null) timeoutWatchdog.cancel();
            // 1. 取消 Reactor 订阅，停止继续消耗 LLM token
            Disposable d = ctx.subscription.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
                log.info("v2 stream cancelled for sessionId={} (client disconnect/timeout)", ctx.conversationId);
            }
            // 1b. Trace 组装并直接落库（不再走定时队列）。中间事件由 TraceSession 在请求期间
            //     缓存（records），assemble 后一次性写入；成功/失败/超时均执行（cleanup 在所有
            //     终止路径触发）。状态标记已在 handleStreamSuccess/handleStreamError/onTimeout 完成。
            //     异步执行，不阻塞 SSE 完成回调（与 answer 落库一致）。
            try {
                if (ctx.traceCtx != null) {
                    if ("RUNNING".equals(ctx.traceCtx.getStatus())) {
                        ctx.traceCtx.markCancelled("CLIENT_DISCONNECTED", "客户端在生成完成前断开连接");
                    }
                    AssembledTrace trace = traceAssembler.assemble(ctx.traceCtx);
                    Mono.fromRunnable(() -> {
                        try {
                            traceBatchWriter.write(trace);
                        } catch (Exception ex) {
                            log.warn("Trace write failed for sessionId={}: {}", ctx.conversationId, ex.getMessage());
                        }
                    }).subscribeOn(Schedulers.boundedElastic()).subscribe();
                }
            } catch (Exception ex) {
                log.warn("Trace assemble failed for sessionId={}: {}", ctx.conversationId, ex.getMessage());
            }
            // 2. 清理本次会话产生的临时 artifact（沙箱文件等）
            try {
                artifactStore.cleanupTask(ArtifactContext.from(ctx.runtimeCtx));
            } catch (Exception ex) {
                log.warn("Artifact cleanup failed for sessionId={}: {}", ctx.conversationId, ex.getMessage());
            }
            // 3. 持久化问答记录（think/answer）到 DB。内容由 processChunk 在 reactor 线程累积，
            //    此处经 SSE 完成回调的 happens-before 可见；answerContent 为空时回退 thinkContent。
            //    异步执行，不阻塞 SSE 完成回调（与 episodic 持久化一致）。
            Mono.fromRunnable(() -> {
                try {
                    saveAnswerIntoDB(ctx);
                } catch (Exception ex) {
                    log.warn("Answer persist failed for sessionId={}: {}", ctx.conversationId, ex.getMessage());
                }
            }).subscribeOn(Schedulers.boundedElastic()).subscribe();
            // 4. 从进行中调用表移除（必须用 (key, value) 两参 remove 防止误删被并发覆盖后的新条目）
            inFlightCalls.remove(callKey, inFlight);
            // 5. 完成 InFlightCall 的 future，唤醒等待的 interrupt 端点
            inFlight.completion().complete(null);
        };
    }

    /**
     * 构造错误消息：对常见的模型重试超时等错误做友好提示，其他直接透传。
     */
    private String buildErrorMessage(Throwable error) {
        return friendlyErrorMessage(error);
    }

    /** 构造重复请求提示内容；具体响应 DTO 由 ResponseStrategy 决定。 */
    static ContentDto inFlightNoticeContent() {
        ContentDto content = new ContentDto();
        content.setContent(IN_FLIGHT_NOTICE);
        content.setAction("");
        content.setTopic("");
        return content;
    }

    static String friendlyErrorMessage(Throwable error) {
//        if (isRetryOrTimeout(error)) {
//            return "请求已达最大重试次数，当前模型资源不足，请稍后再试。";
//        }
//        return "模型服务暂时不可用，请稍后重试";
        return "请求模型超时,请稍后重试";
    }

    private static boolean isRetryOrTimeout(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = (current.getClass().getName() + " " + current.getMessage()).toLowerCase(Locale.ROOT);
            if (text.contains("retries exhausted") || text.contains("retry exhausted")
                    || text.contains("model request timeout") || text.contains("timeout")
                    || text.contains("timed out") || text.contains("read timed out")
                    || text.contains("超时")) {
                return true;
            }
        }
        return false;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * 构造运行时上下文：填充 sessionId、userId（空则用 "anonymous"）、
     * 并把用户原始问题以 "lastQuestion" 为键存入上下文，供中间件 / hooks 读取。
     */
    private RuntimeContext buildRuntimeContext(String sessionId, String userId, String lastQuestion) {
        RuntimeContext.Builder builder = RuntimeContext.builder()
                .sessionId(sessionId);
        if (userId != null && !userId.isBlank()) {
            builder.userId(userId);
        } else {
            builder.userId("anonymous");
        }
        // 把用户问题放进上下文，供中间件 / hooks 访问
        builder.put("lastQuestion", lastQuestion);
        return builder.build();
    }


    /** 从 {@link Msg} 中提取纯文本内容，msg 为 null 时返回 null。 */
    private String extractText(Msg msg) {
        if (msg == null) return null;
        return msg.getTextContent();
    }


    /**
     * 构造进行中调用表的键：{@code "<userId>:<sessionId>"}。
     * userId 为空时统一使用 "__anon__"，保证匿名用户也能正确区分会话。
     */
    private static String callKey(String userId, String sessionId) {
        String uid = (userId == null || userId.isBlank()) ? "__anon__" : userId;
        return uid + ":" + sessionId;
    }

    /**
     * 查询指定会话当前是否在进行中的流式调用。
     * <p>供 {@code POST /v2/ai/chat/interrupt} 端点使用：
     * <ul>
     *   <li>返回 null：无进行中调用，interrupt 端点可直接启动新的 resume 流</li>
     *   <li>返回非 null：可等待 {@link InFlightCall#completion()} 完成（带超时），
     *       超时后可强制 dispose {@link InFlightCall#subscription()} 停止 LLM token 消耗</li>
     * </ul>
     */
    @Override
    public InFlightCall getInFlightCall(String userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        return inFlightCalls.get(callKey(userId, sessionId));
    }


    /**
     * 保存问答记录到数据库，包含 think（思考）和 answer（结果）两个独立字段。
     *
     * <p>内容由 {@link #processChunk} 在 reactor 线程累积：{@code thinkContent} 收集所有流式
     * 增量（TextBlockDeltaEvent + ThinkingBlockDeltaEvent），{@code answerContent} 仅由
     * {@link AgentResultEvent} 的最终结果文本填充。当最终结果 Msg 不含 TextBlock（以 tool_use
     * 收尾、或 supervisor 返回非文本结果）时 {@code answerContent} 为空，此时回退到
     * {@code thinkContent}（流式增量已累积完整答案，与 V2ChatStreamServiceImpl 一致），保证
     * 最终答案不丢。两者皆空（流式未产出文本，如早期异常）时跳过入库，避免写空行。
     */
    private void saveAnswerIntoDB(StreamContext ctx) {
        if (ctx.req == null || StringUtils.isEmpty(ctx.req.getConversationId())) {
            return;
        }
        String think = ctx.thinkContent.toString();
        String answer = ctx.answerContent.toString();
        log.info("saveAnswerIntoDB: sessionId={} thinkLen={} answerLen={}",
                ctx.conversationId, think.length(), answer.length());
        if (StringUtils.isBlank(answer)) {
            answer = think;
        }
        if (StringUtils.isBlank(think) && StringUtils.isBlank(answer)) {
            log.warn("saveAnswerIntoDB skipped: think/answer both blank for sessionId={}", ctx.conversationId);
            return;
        }
        QuestionAnswerDto dto = createAnswerInit(ctx.req, think, answer);
        saveAnswerIntoDB(dto);
    }

    private QuestionAnswerDto createAnswerInit(ChatRequest chatReqDTO, String thinkContent, String answerContent) {
        QuestionAnswerDto questionAnswerDTO = new QuestionAnswerDto();
        questionAnswerDTO.setUserId(chatReqDTO.getUserId());
        questionAnswerDTO.setQuestion(chatReqDTO.getQuestion());
        questionAnswerDTO.setAnsUUID(chatReqDTO.getConversationId());
        questionAnswerDTO.setConversationId(chatReqDTO.getConversationId());
        questionAnswerDTO.setFromType(chatReqDTO.getFromType());
        questionAnswerDTO.setThink(thinkContent);
        questionAnswerDTO.setAnswer(answerContent);
        return questionAnswerDTO;
    }

    private void saveAnswerIntoDB(QuestionAnswerDto questionAnswerDTO) {
        if (mainAgentMapper == null) {
            return;
        }
        if (ObjectUtil.isNotNull(questionAnswerDTO) && StringUtils.isNotEmpty(questionAnswerDTO.getConversationId())) {
            // 根据id查询是否有记录
            QuestionAnswerDto historyQuestionAnswer = mainAgentMapper.selectAnswerRecordByTaskId(questionAnswerDTO.getConversationId());
            if (ObjectUtil.isEmpty(historyQuestionAnswer)) {
                questionAnswerDTO.setAnsUUID(questionAnswerDTO.getConversationId());
                mainAgentMapper.insertAiUserTable(questionAnswerDTO);
                mainAgentMapper.insertAnswerTable(questionAnswerDTO);
            }
            mainAgentMapper.insertToQualityAnalysisConversationAnswer(questionAnswerDTO);
        }
    }
}
