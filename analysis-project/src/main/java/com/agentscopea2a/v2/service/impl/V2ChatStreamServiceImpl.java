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
package com.agentscopea2a.v2.service.impl;

import com.agentscopea2a.dto.ChatRequest;
import com.agentscopea2a.dto.response.ContentDto;
import com.agentscopea2a.dto.response.TextManagerResponseDto;
import com.agentscopea2a.dto.response.TextPayload;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.dto.response.TextResponseDto;
import com.agentscopea2a.dto.response.ThinkManagerResponseDto;
import com.agentscopea2a.dto.response.ThinkPayload;
import com.agentscopea2a.dto.response.ThinkResponseDto;
import com.agentscopea2a.entity.AiChatResult;
import com.agentscopea2a.v2.artifact.ArtifactContext;
import com.agentscopea2a.v2.artifact.ArtifactStore;
import com.agentscopea2a.v2.exception.TooManyRequestsException;
import com.agentscopea2a.v2.hooks.ScriptExecOutputExtractor;
import com.agentscopea2a.v2.hooks.ToolCallTrackingHook;
import com.agentscopea2a.v2.memory.EpisodicMemory;
import com.agentscopea2a.v2.runner.HarnessA2aRunnerV2;
import com.agentscopea2a.v2.router.CoverageGap;
import com.agentscopea2a.v2.router.DirectRouteSeam;
import com.agentscopea2a.v2.router.RouteCode;
import com.agentscopea2a.v2.router.RouterDecision;
import com.agentscopea2a.v2.router.TriState;
import com.agentscopea2a.v2.service.V2ChatStreamService;
import com.agentscopea2a.v2.skills.DirectSkillExecutor;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import com.agentscopea2a.v2.tools.ToolCallCollector;
import com.agentscopea2a.v2.trace.assembler.TraceAssembler;
import com.agentscopea2a.v2.trace.collector.TraceSession;
import com.agentscopea2a.v2.trace.model.AssembledTrace;
import com.agentscopea2a.v2.trace.writer.TraceQueue;
import com.agentscopea2a.v2.verify.TriggerLevelResolver;
import com.agentscopea2a.v2.verify.VerificationContext;
import com.agentscopea2a.v2.verify.VerificationRecorder;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.SubagentExposedEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockStartEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.harness.agent.sandbox.SandboxException;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;


@Service
public class V2ChatStreamServiceImpl implements V2ChatStreamService {

    private static final Logger log = LoggerFactory.getLogger(V2ChatStreamServiceImpl.class);
    /** SSE 连接超时时间：10 分钟（单位毫秒），覆盖长思考 / 工具调用场景 */
    private static final long SSE_TIMEOUT = 600_000L;

    /** 默认 agent 身份字段（请求未带时回填），与 v1 保持一致 */
    private static final String DEFAULT_AGENT_ID = "7";
    private static final String DEFAULT_AGENT_NAME = "数字QA助手";
    private static final String DEFAULT_FROM_TYPE = "HXY";

    private final HarnessA2aRunnerV2 runner;
    private final ArtifactStore artifactStore;
    private final EpisodicMemory episodicMemory;
    private final TriggerLevelResolver triggerLevelResolver;
    private final VerificationRecorder verificationRecorder;
    private final TraceAssembler traceAssembler;
    private final TraceQueue traceQueue;
    private final DimensionStateManager dimensionStateManager;
    private final DirectSkillExecutor directSkillExecutor;
    private final ScriptExecTool scriptExecTool;
    /** §10.4 两段式挂接缝 (1A-2d); optional 注入 — 测试直接构造本类时可为 null (等价 flag OFF)。 */
    private volatile DirectRouteSeam directRouteSeam;
    /** 1A-8 Probe 执行器 (只读探测, PROBE_THEN_AGENT 轮); optional 注入。 */
    private volatile com.agentscopea2a.v2.probe.DirectProbeExecutor directProbeExecutor;
    /** 1A-6 Probe 证据暂存 (Probe 轮 put, EvidenceInjectionHook 读, 轮末 clear); optional 注入。 */
    private volatile com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore;
    /** 满足度判定器 (docs/202612 方案 §4, PROBE_SUCCESS 轮渲染后裁决); flag OFF 不装配。 */
    private volatile com.agentscopea2a.v2.probe.ProbeSatisfactionJudge probeSatisfactionJudge;
    /** iform 弹窗表单配置服务 (2026/12/15 方案A: chat 请求带 scriptId 时直执行); optional 注入。 */
    private volatile com.agentscopea2a.v2.iform.IformFormConfigService iformFormConfigService;

    /** qform 问数模块配置服务 (2026/12/21 问数方案 §7.2: chat scripts 数组直执行); optional 注入。 */
    private volatile com.agentscopea2a.v2.qform.QFormModuleConfigService qFormModuleConfigService;

    /** qform 管线参数组装开关 (2026/12/28 方案B): ON 时 scripts 数组仅作路由钉, 参数走 NL 同源
     *  管线 (planForScripts); OFF = 存量前端参数轨 (normalizeScriptParams)。默认 false 灰度。 */
    @org.springframework.beans.factory.annotation.Value("${qform.pipeline-params.enabled:false}")
    private boolean qformPipelineParamsEnabled;

    /** tool_call_start 事件的 toolInput JSON 序列化用; ObjectMapper 读写线程安全。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper EVENT_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();


    /**
     * 按 {@code "<userId>:<conversationId>"} 维度记录进行中的调用。
     * 用于：
     * <ul>
     *   <li>同会话并发请求拒绝（putIfAbsent 语义）</li>
     *   <li>{@code /v2/ai/chat/interrupt} 端点查找当前订阅、等待其清理完成</li>
     * </ul>
     */
    private final ConcurrentHashMap<String, InFlightCall> inFlightCalls = new ConcurrentHashMap<>();

    public V2ChatStreamServiceImpl(HarnessA2aRunnerV2 runner, ArtifactStore artifactStore,
                                    EpisodicMemory episodicMemory,
                                    TriggerLevelResolver triggerLevelResolver,
                                    VerificationRecorder verificationRecorder,
                                    TraceAssembler traceAssembler,
                                    TraceQueue traceQueue,
                                    DimensionStateManager dimensionStateManager,
                                    DirectSkillExecutor directSkillExecutor,
                                    ScriptExecTool scriptExecTool) {
        this.runner = runner;
        this.artifactStore = artifactStore;
        this.episodicMemory = episodicMemory;
        this.triggerLevelResolver = triggerLevelResolver;
        this.verificationRecorder = verificationRecorder;
        this.traceAssembler = traceAssembler;
        this.traceQueue = traceQueue;
        this.dimensionStateManager = dimensionStateManager;
        this.directSkillExecutor = directSkillExecutor;
        this.scriptExecTool = scriptExecTool;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDirectRouteSeam(DirectRouteSeam directRouteSeam) {
        this.directRouteSeam = directRouteSeam;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDirectProbeExecutor(com.agentscopea2a.v2.probe.DirectProbeExecutor directProbeExecutor) {
        this.directProbeExecutor = directProbeExecutor;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProbeEvidenceStore(com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore) {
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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQFormModuleConfigService(
            com.agentscopea2a.v2.qform.QFormModuleConfigService qFormModuleConfigService) {
        this.qFormModuleConfigService = qFormModuleConfigService;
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
        /** 工具调用采集器，供 cleanup 持久化 episodic 记忆 + 事件转发 processPayload */
        final ToolCallCollector collector;
        /** V3.0 验证上下文，供 cleanup 落盘事件流 */
        final VerificationContext verificationCtx;
        /** 请求级 Trace 会话，供 cleanup 调用 traceAssembler 落库到 ClickHouse */
        final TraceSession traceCtx;
        /** 用户原始消息，供 cleanup 组装 episodic session messages */
        final Msg userMsg;
        /** episodic session 维度标识 */
        final String episodicSessionId;
        /** 持有 Reactor Disposable，供 cleanup 取消订阅 */
        final AtomicReference<Disposable> subscription = new AtomicReference<>();
        /** 保证 cleanup 只执行一次（onCompletion / onTimeout / onError 可能多次触发） */
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        /** 是否已发送过"执行中"，用于保证"执行中"和"已执行"成对出现 */
        final AtomicBoolean hasSentExecuting = new AtomicBoolean(false);
        /**
         * Source agent name for the current event - null for main agent events,
         * "analyze_data" etc for subagent events mirrored by SubagentEventForwardingMiddleware.
         * Set per-event in processChunk; reset to null in handleStream* terminal calls.
         * Read by the strategy to populate AiChatResult.source so the frontend can
         * route subagent text_block_delta chunks to a dedicated subagent bubble.
         */
        String currentSource = null;

        StreamContext(SseEmitter emitter, ChatRequest req, RuntimeContext runtimeCtx,
                      ToolCallCollector collector, Msg userMsg, String episodicSessionId,
                      VerificationContext verificationCtx, TraceSession traceCtx) {
            this.emitter = emitter;
            this.req = req;
            this.runtimeCtx = runtimeCtx;
            this.collector = collector;
            this.userMsg = userMsg;
            this.episodicSessionId = episodicSessionId;
            this.verificationCtx = verificationCtx;
            this.traceCtx = traceCtx;
            this.conversationId = req.getConversationId();
            this.userId = req.getUserId();
            this.ansUUID = req.getConversationId();
            this.agentId = StringUtils.defaultIfBlank(req.getAgentId(), DEFAULT_AGENT_ID);
            this.agentName = StringUtils.defaultIfBlank(req.getAgentName(), DEFAULT_AGENT_NAME);
            this.formType = StringUtils.defaultIfBlank(req.getFromType(), DEFAULT_FROM_TYPE);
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

    /**
     * V2 端点 (/v2/ai/chat) 服务的 Plan-Machine React 前端 originally designed for the
     * {@link AiChatResult} DTO (lineResult/resultAll/source). Emit AiChatResult so the
     * frontend's dual-format chat.ts handler reads lineResult (chunk) and routes by
     * source to the correct bubble (main reply vs subagent bubble).
     *
     * <p>The /ai/chat endpoint (upgrade Vue frontend) is served by
     * {@link com.agentscopea2a.v2.service.impl.ChatStreamServiceImpl} which keeps the
     * new ThinkManagerResponseDto/TextManagerResponseDto format - both DTOs coexist,
     * each endpoint speaks the format its frontend was built for.
     */
    private final ResponseStrategy managerStrategy = new ResponseStrategy() {
        @Override
        public void sendThink(StreamContext ctx, ThinkPayload payload) {
            AiChatResult result = AiChatResult.builder()
                    .code(200)
                    .ansUUID(ctx.ansUUID)
                    .conversationId(ctx.conversationId)
                    .formType(ctx.formType)
                    .agentId(ctx.agentId)
                    .agentName(ctx.agentName)
                    .lineResult(payload.getContent())
                    .resultAll(ctx.thinkContent.toString())
                    .source(ctx.currentSource)
                    .build();
            safeSendEvent(ctx.emitter, "text_block_delta", result);
        }

        @Override
        public void sendText(StreamContext ctx, TextPayload payload) {
            // Terminal "done" event - the full answer text goes in both lineResult
            // and resultAll. The frontend's done handler reads resultAll to replace
            // the streaming think text with the final answer.
            AiChatResult result = AiChatResult.builder()
                    .code(200)
                    .ansUUID(ctx.ansUUID)
                    .conversationId(ctx.conversationId)
                    .formType(ctx.formType)
                    .agentId(ctx.agentId)
                    .agentName(ctx.agentName)
                    .lineResult(payload.getContent())
                    .resultAll(payload.getContent())
                    .source(ctx.currentSource)
                    .build();
            safeSendEvent(ctx.emitter, "done", result);
        }

        @Override
        public void sendError(StreamContext ctx, Throwable error) {
            String msg = buildErrorMessage(error);
            AiChatResult result = AiChatResult.builder()
                    .code(500)
                    .errorMsg(error.getMessage())
                    .ansUUID(ctx.ansUUID)
                    .conversationId(ctx.conversationId)
                    .formType(ctx.formType)
                    .agentId(ctx.agentId)
                    .agentName(ctx.agentName)
                    .lineResult(msg)
                    .resultAll(msg)
                    .source(ctx.currentSource)
                    .build();
            safeSendEvent(ctx.emitter, "done", result);
        }
    };

    private final ResponseStrategy publicStrategy = managerStrategy;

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
        // 判断 managerMode 必须在回填默认值之前，否则会被默认值覆盖
        boolean managerMode = StringUtils.isNoneEmpty(req.getAgentName());
        if (!managerMode) {
            req.setAgentId(DEFAULT_AGENT_ID);
            req.setAgentName(DEFAULT_AGENT_NAME);
            req.setFromType(DEFAULT_FROM_TYPE);
        }
        ResponseStrategy strategy = managerMode ? managerStrategy : publicStrategy;

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);

        String text = req.getQuestion();
        String userId = req.getUserId();
        String conversationId = req.getConversationId();

        // iform 弹窗表单直执行轨（2026/12/15 方案A）：chat 请求携带 scriptId 结构化载荷时
        // 跳过 NLP 维度管线（clarify 消费/登记、planAll），参数经 normalizeSubmit 白名单
        // 重过滤后走 runDirectExecution 复用 script_exec SSE 渲染。
        boolean iformExec = StringUtils.isNotBlank(req.getScriptId());
        boolean qformExec = req.getScripts() != null && !req.getScripts().isEmpty();
        boolean structuredExec = iformExec || qformExec;

        // 构造调用键：同一 (userId, conversationId) 只允许一个进行中的流式调用
        String callKey = callKey(userId, conversationId);
        InFlightCall inFlight = new InFlightCall();
        // putIfAbsent：若已存在同会话的进行中调用，直接拒绝，防止并发覆盖 / 重复消耗 LLM token
        InFlightCall existing = inFlightCalls.putIfAbsent(callKey, inFlight);
        if (existing != null) {
            emitter.completeWithError(new TooManyRequestsException(
                    "Session " + conversationId + " already has an in-flight call; "
                            + "wait for it to finish or use POST /v2/ai/chat/interrupt to redirect"));
            return emitter;
        }

        // 工具调用采集器：记录本轮对话触发的工具调用上下文，供 episodic 记忆持久化使用
        // ── P3 歧义反问状态机（docs/dimension-alias-config-plan.md §6，确定性短路）──
        // 上一轮登记了待确认歧义 → 本轮回复先做确定性匹配（序号/候选名），命中则把
        // 口语词替换为标准名作为本轮问题；未命中丢弃 pending，按普通问题放行。
        String clarifiedQuestion = structuredExec ? null : dimensionStateManager.consumeClarification(text);
        if (clarifiedQuestion != null) {
            req.setQuestion(clarifiedQuestion);
            text = clarifiedQuestion;
        }
        // 本轮问题仍含同维度一对多歧义 → 登记 pending，后续短路反问（不启 agent）
        String clarifyPrompt = structuredExec ? null : dimensionStateManager.startClarificationIfAmbiguous(text);

        ToolCallCollector collector = new ToolCallCollector(text);

        // 构造用户消息（纯文本内容块）
        Msg userMsg = Msg.builder().role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();

        // 构造运行时上下文：携带 sessionId / userId / lastQuestion 供中间件 / hooks 访问
        RuntimeContext ctx = buildRuntimeContext(conversationId, userId, text);

        // Trace 监控：创建请求级 TraceSession 并放入 RuntimeContext，让 AiChatRestToolCallTrackingToDbHook
        // 不再 no-op，能 capture 每轮 LLM 输入 (system_message + input_messages) 和工具入参/返回。
        // cleanup 时由 traceAssembler 组装后 traceQueue.offer 落库到 ClickHouse。
        TraceSession traceCtx = new TraceSession(conversationId, UUID.randomUUID().toString(), userId, "v2_chat", text);
        ctx.put(TraceSession.KEY, traceCtx);

        // 把工具调用采集器放进上下文，供 ToolCallTrackingHook 在工具调用时写入
        ctx.put(ToolCallTrackingHook.COLLECTOR_CTX_KEY, collector);

        // V3.0: 创建请求级 VerificationContext 并放入 RuntimeContext，供 VerificationHook 读取
        VerificationContext verificationCtx = new VerificationContext(conversationId, userId, text);
        verificationCtx.setTriggerLevel(triggerLevelResolver.resolveLevel(text));
        ctx.put(VerificationContext.VERIFY_CTX_KEY, verificationCtx);

        // ParentEmitterCarrier: holds the parent agent's AgentEventEmitter so subagent
        // middleware (SubagentEventForwardingMiddleware) can mirror subagent events to
        // the parent's SSE stream. The emitter is populated mid-stream by the
        // Flux.deferContextual wrapper below (which reads it from the Reactor context
        // where ReActAgent.buildAgentStream wrote it). The carrier itself is put into
        // RuntimeContext here so AgentSpawnTool.execLocalSync's
        // RuntimeContext.builder(ctx).from(ctx) clones it into the subagent's context.
        com.agentscopea2a.v2.middleware.ParentEmitterCarrier parentEmitterCarrier =
                new com.agentscopea2a.v2.middleware.ParentEmitterCarrier();
        ctx.put(com.agentscopea2a.v2.middleware.ParentEmitterCarrier.class, parentEmitterCarrier);

        // Store the SseEmitter on RuntimeContext so ToolCallTrackingHook can send a
        // supplementary "tool_output" SSE event directly from PostActing. This is
        // necessary because the framework's tool_result_end AgentEvent fires BEFORE
        // PostActing (the hook chain runs after the agent's acting middleware returns),
        // so when the SSE handler reads the collector at tool_result_end time, the
        // output hasn't been captured yet. By having PostActing send the output as a
        // separate SSE event (keyed by toolCallId), the frontend can match it to the
        // existing ActivityFeed row and render the collapsible "出参" panel.
        ctx.put(ToolCallTrackingHook.EMITTER_CTX_KEY, emitter);
        ctx.put(ToolCallTrackingHook.SSE_META_CTX_KEY,
                new ToolCallTrackingHook.SseMeta(
                        // ansUUID / agentId / agentName / formType are already resolved in StreamContext
                        // after the managerMode check above; read from req directly for consistency.
                        req.getConversationId(),
                        StringUtils.defaultIfBlank(req.getAgentId(), DEFAULT_AGENT_ID),
                        StringUtils.defaultIfBlank(req.getAgentName(), DEFAULT_AGENT_NAME),
                        StringUtils.defaultIfBlank(req.getFromType(), DEFAULT_FROM_TYPE),
                        conversationId));

        // Pin the main agent's ArtifactContext on RuntimeContext so sub-agents (which get a
        // different sessionId="sub-xxx" from AgentSpawnTool) still use the parent's artifact
        // bucket. Without this, ArtifactHandoffHook writes CSVs to the sub-agent's bucket,
        // and ArtifactAccessMiddleware allows paths under /workspace/artifacts/<user>/<sub-xxx>/
        // instead of the parent's /workspace/artifacts/<user>/<conversationId>/.
        // RuntimeContext.builder(ctx).from(ctx) in AgentSpawnTool clones all keys, so
        // the sub-agent inherits this pinned context automatically.
        com.agentscopea2a.v2.artifact.ArtifactContext mainArtifactCtx =
                com.agentscopea2a.v2.artifact.ArtifactContext.from(ctx);
        ctx.put(com.agentscopea2a.v2.artifact.ArtifactContext.class, mainArtifactCtx);

        // Episodic memory session_id: "user:<userId>:<conversationId>" so that:
        // 1) TraceMiner.loadSessions can group by session_id (each request = one session)
        // 2) extractUserId can parse userId from the "user:userId:..." prefix
        // 3) findActiveUsers fallback (session_id LIKE 'user:%') still discovers the rows
        String episodicUserId = userId != null && !userId.isBlank() ? userId : "anonymous";
        String episodicSessionId = "user:" + episodicUserId + ":" + conversationId;

        // 把 per-request 状态收拢进 StreamContext（参考 v1 流处理模式）
        StreamContext streamCtx = new StreamContext(emitter, req, ctx, collector, userMsg, episodicSessionId, verificationCtx, traceCtx);

        // 清理逻辑：取消订阅、清理 artifact、持久化 episodic 记忆、移除进行中调用标记
        Runnable cleanup = buildCleanup(streamCtx, callKey, inFlight);

        // 注册 SSE 生命周期回调：三种终止路径都走同一个幂等 cleanup（参考 v1 流处理模式）
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            // Trace 状态标记：标记 TIMEOUT（RUNNING -> TIMEOUT）。先于 cleanup 调用，
            // 随后 cleanup 的 assemble 看到的就是 TIMEOUT 终态。
            try {
                if (streamCtx.traceCtx != null) {
                    streamCtx.traceCtx.markTimeout();
                }
            } catch (Exception te) {
                log.warn("Trace markTimeout failed for sessionId={}: {}", streamCtx.conversationId, te.getMessage());
            }
            cleanup.run();
        });
        emitter.onError(e -> cleanup.run());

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
                log.info("iform direct-exec via chat: sessionId={} scriptId={} params={}",
                        conversationId, req.getScriptId(), sub.params().keySet());
                Mono.fromRunnable(() -> runDirectExecution(streamCtx, strategy, plan, cleanup))
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe();
            } catch (Exception e) {
                log.warn("iform direct-exec rejected: sessionId={} scriptId={}: {}",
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
            // 拍板，参数组装改走 NL 同源管线（planForScripts 用拼装问题文本跑公共段提取 +
            // per-skill buildParams，粒度仲裁/分布下钻/台账校验与自然语言轨同源），消除表单轨
            // (前端 buildScriptParams 直拼) 与 NL 轨的参数两套真相源。管线判定为空（scriptId
            // 无对应 active skill/权限/mapping）或异常时回退存量前端参数轨（normalizeScriptParams
            // 白名单重过滤），保底不破坏既有表单链路。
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
                    // 与 NL 短路轨同口径：正式写维度状态（继承/别名/clarifiedPeer 回填），
                    // 追问轮/后续自然语言轮共享同一份状态
                    dimensionStateManager.processQuestionInContext(ctx, text);
                }
                log.info("qform direct-exec via chat: sessionId={} mode={} scripts={}",
                        conversationId, pipelineMode ? "pipeline" : "legacy-params",
                        qformPlans.stream().map(DirectSkillExecutor.DirectExecutionPlan::scriptId).toList());
                final java.util.List<DirectSkillExecutor.DirectExecutionPlan> finalPlans = qformPlans;
                reactor.core.publisher.Mono.fromRunnable(
                                () -> runDirectExecutionMulti(streamCtx, strategy, finalPlans, cleanup))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                        .subscribe();
            } catch (Exception e) {
                log.warn("qform direct-exec rejected: sessionId={} scripts={}: {}",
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
            // 歧义短路轮：不启 agent（零 token、不写 ResponseCache），直接经 "done" 事件
            // 下发反问文本。⚠️ 在 stream() 返回 emitter 之前 complete，Spring 不会派发
            // onCompletion 回调（E2E 实测 inFlight 永不清理、会话被锁），故显式跑 cleanup
            // 兜底；cleanup 为 CAS 幂等，若回调稍后仍触发不会重复执行。
            log.info("Ambiguous alias in question for sessionId={}, short-circuiting with clarify prompt",
                    conversationId);
            strategy.sendText(streamCtx, TextPayload.chunk(clarifyPrompt, true));
            emitter.complete();
            cleanup.run();
            return emitter;
        }

        // ── Skill 直接执行短路（docs/history/skill-direct-exec-plan.md §6）──
        // 内网 LLM 基本不可用: 命中配置了 script_id 的 top-1 skill 时由 Java 直接调
        // script_exec 脚本; planAll 为空 (未命中/未配置/缺参/权限) 则照常走 LLM 链路。
        // §10.4 两段式 (1A-2d): flag ON 时经 DirectRouteSeam 预检+主判定; flag OFF →
        // empty → 既有 planAll 链路逐字节一致 (NG-19)。
        if (directSkillExecutor != null) {
            DimensionState previousState = ctx.get("dimensionState", DimensionState.class);
            java.util.Optional<DirectRouteSeam.Result> routed = directRouteSeam == null
                    ? java.util.Optional.empty()
                    : directRouteSeam.intercept(text, userId, conversationId, previousState);
            java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans;
            boolean agentFallback = false;
            boolean probeThenAgent = false;
            if (routed.isPresent()) {
                plans = routed.get().plans();
                // PROBE_THEN_AGENT (1A-8: 先只读探测再落穿) / AGENT_FALLBACK:
                // 不走原执行循环, 不写维度状态 (WP-1 ISOLATE), 落穿 LLM 链路
                agentFallback = routed.get().verdict() == DirectRouteSeam.Verdict.AGENT;
                probeThenAgent = routed.get().verdict() == DirectRouteSeam.Verdict.PROBE;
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
                        log.info("Direct skill execution missing-params ask: sessionId={} skill={} missing={}",
                                conversationId, plan.skillName(), plan.missingAsk());
                        sendDimensionExtractEvent(streamCtx, plan, routed.orElse(null));
                        strategy.sendText(streamCtx, TextPayload.chunk(
                                DirectSkillExecutor.askPrompt(plan), true));
                        emitter.complete();
                        cleanup.run();
                        return emitter;
                    }
                    log.info("Direct skill execution short-circuit: sessionId={} skill={} scriptId={}",
                            conversationId, plan.skillName(), plan.scriptId());
                    sendDimensionExtractEvent(streamCtx, plan, routed.orElse(null));
                    Mono.fromRunnable(() -> runDirectExecution(streamCtx, strategy, plan, cleanup))
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
                    return emitter;
                }
                // 多 skill 命中混合轮 (多skill命中全部直接执行方案.md §4.5): exec 段按提及序
                // 串行执行, ask 段在全部结果后反问 (拍板①方案B, 混排契约待前端确认, 开关默认关)。
                log.info("Direct skill multi-execution short-circuit: sessionId={} plans={}",
                        conversationId,
                        plans.stream().map(DirectSkillExecutor.DirectExecutionPlan::skillName).toList());
                for (DirectSkillExecutor.DirectExecutionPlan p : plans) {
                    sendDimensionExtractEvent(streamCtx, p, routed.orElse(null));
                }
                Mono.fromRunnable(() -> runDirectExecutionMulti(streamCtx, strategy, plans, cleanup))
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe();
                return emitter;
            }
            if (probeThenAgent) {
                // 1A-8 PROBE_THEN_AGENT (§14/§16/§17.3): 只读探测 → PR-1/PR-2 渲染 (渲染≠请求
                // 完成, ISO-7) → 证据暂存 (NG-12) → 落穿 LLM 链路。不写维度状态 (WP-1 ISOLATE)。
                final String probeQuestion = text;
                log.info("Probe-then-agent round: sessionId={} plans={}",
                        conversationId,
                        plans.stream().map(DirectSkillExecutor.DirectExecutionPlan::skillName).toList());
                Mono.fromRunnable(() -> runProbeThenAgent(streamCtx, strategy,
                                routed.get(), probeQuestion, plans, userMsg, ctx, inFlight))
                        .subscribeOn(Schedulers.boundedElastic())
                        .subscribe();
                return emitter;
            }
        }

        // 在 boundedElastic 调度器上异步启动流式订阅，避免阻塞 Servlet 容器线程
        launchAgentStream(streamCtx, strategy, userMsg, ctx, inFlight);

        return emitter;
    }

    /**
     * Agent 链路启动体（1A-8 从 stream() 提取，直执落穿与 Probe-then-Agent 轮共用）：
     * boundedElastic 上触发 runner 事件流订阅，句柄写入 streamCtx/inFlight。
     */
    private void launchAgentStream(StreamContext streamCtx, ResponseStrategy strategy,
                                   Msg userMsg, RuntimeContext ctx, InFlightCall inFlight) {
        Mono.fromRunnable(() -> {
            try {
                // 核心：触发 Agent 流式事件流（文本增量、工具调用、最终结果等事件）
                // 事件类型基类为 io.agentscope.core.event.AgentEvent
                Flux<AgentEvent> eventFlux = runner.streamEvents(List.of(userMsg), ctx);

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
     * Probe-then-Agent 轮（1A-8，§14/§16/§17.3）：boundedElastic 上先跑只读探测
     * （ProbeBudget 约束，WP-2 台账写点由域标记 SKIP），按 PR-1 渲染探测结果、PR-2
     * 渲染失败段（Agent 继续），证据束暂存供 EvidenceInjectionHook 在 Agent PreCall
     * 注入（NG-12 完整原始请求），最后落穿 Agent 链路。渲染 ≠ 请求完成（ISO-7）：
     * 本方法不 complete emitter，输出由 Agent 流接管收尾。
     */
    private void runProbeThenAgent(StreamContext ctx, ResponseStrategy strategy,
                                   DirectRouteSeam.Result routed, String question,
                                   java.util.List<DirectSkillExecutor.DirectExecutionPlan> plans,
                                   Msg userMsg, RuntimeContext runtimeCtx, InFlightCall inFlight) {
        try {
            ctx.hasSentExecuting.set(true);
            // 直执同款开头（2026-11-30 拍板）：维度解析卡片 + 已匹配技能进度先行，
            // 探测结果随 answer_partial 直接渲染，Probe 说明性内容放结果之后
            for (DirectSkillExecutor.DirectExecutionPlan plan : plans) {
                if (plan == null || plan.needsAsk() || plan.scriptId() == null
                        || plan.scriptId().isBlank()) {
                    continue;
                }
                sendDimensionExtractEvent(ctx, plan, routed);
                strategy.sendThink(ctx, ThinkPayload.progress("已匹配技能「"
                        + plan.skillName() + "」，直接执行脚本 " + plan.scriptId() + "…"));
            }
            com.agentscopea2a.v2.probe.ProbeOutcome outcome = directProbeExecutor == null
                    ? new com.agentscopea2a.v2.probe.ProbeOutcome(
                            com.agentscopea2a.v2.probe.ProbeState.PROBE_NO_DIRECT_PLAN,
                            java.util.List.of(), false)
                    : directProbeExecutor.probe(plans);
            renderProbeOutcome(ctx, outcome);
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
            strategy.sendThink(ctx, ThinkPayload.progress(
                    "以上为只读探测结果，接下来交给分析智能体补充完整结论…"));
        } catch (Exception e) {
            // PR-2/ISO-8: Probe 失败不阻断 Agent 链路, 降级为纯 Agent 轮
            log.error("Probe round failed, degrading to pure agent: sessionId={}",
                    ctx.conversationId, e);
        }
        try {
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
            }
        } catch (Exception e) {
            log.warn("Probe think-done 发送失败: sessionId={}", ctx.conversationId, e);
        }
        launchAgentStream(ctx, strategy, userMsg, runtimeCtx, inFlight);
    }

    /**
     * SATISFIED 终局收尾（方案 §5.1，runDirectExecution :954-1000 同款语义）：
     * think done → done 终态事件（resultAll = 探测段全文，前端整段替换）→ trace 成功
     * → emitter.complete()（onCompletion 触发幂等 cleanup，clearProbeEvidence 走既有
     * 单轮生命周期）。不 recordResult（§3.3 拍板，ISO-1/ISO-5 维持）。
     */
    private void finalizeProbeSatisfied(StreamContext ctx, ResponseStrategy strategy) {
        try {
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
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

    /**
     * PR-1/PR-2 渲染（§17.3）：探测结果与直接执行轮同款 UX —— ActivityFeed 工具事件
     * （带“探测”标注）+ 有数据段 fenced stdout 并入答案；失败/空/超时/预算截除段渲染
     * fail 块文案后继续（PR-2）。只渲染不 recordResult（ISO-1，台账写点 SKIP）。
     *
     * <p>有数据段额外即时下发 answer_partial 非终态事件（2026-11-30 拍板）：pm 前端
     * 收到即渲染主气泡但不收尾，Agent 结论由 done 整段替换 —— 探测秒级可见。
     */
    private void renderProbeOutcome(StreamContext ctx,
                                    com.agentscopea2a.v2.probe.ProbeOutcome outcome) {
        for (com.agentscopea2a.v2.probe.ProbeInvocationResult r : outcome.results()) {
            String toolCallId = UUID.randomUUID().toString();
            String inputJson;
            try {
                inputJson = EVENT_JSON.writeValueAsString(r.params());
            } catch (Exception e) {
                inputJson = String.valueOf(r.params());
            }
            boolean hasData = r.hasData();
            try {
                ctx.collector.recordByToolCallId(toolCallId, "script_exec", inputJson);
                AiChatResult start = AiChatResult.builder()
                        .code(0).eventType("tool_call_start")
                        .lineResult("🔧 调用工具：script_exec（探测）")
                        .toolCallId(toolCallId).toolCallName("script_exec")
                        .toolInput(inputJson)
                        .build();
                safeSendEvent(ctx.emitter, "tool_call_start", start);

                ctx.collector.updateOutputByToolCallId(toolCallId,
                        r.stdout() == null ? "" : r.stdout());
                AiChatResult end = AiChatResult.builder()
                        .code(0).eventType("tool_result_end")
                        .lineResult(hasData ? "✅ 完成：script_exec（探测）" : "❌ 失败：script_exec（探测）")
                        .toolCallId(toolCallId).toolCallName("script_exec")
                        .toolCallState(hasData ? "SUCCESS" : "ERROR")
                        .toolInput(inputJson)
                        .toolOutput(r.stdout() == null ? String.valueOf(r.error()) : r.stdout())
                        .build();
                safeSendEvent(ctx.emitter, "tool_result_end", end);
            } catch (Exception e) {
                log.warn("Probe 工具事件渲染失败 (不影响答案流): sessionId={}", ctx.conversationId, e);
            }
            String segment = hasData
                    ? fenceStdout(r.stdout())
                    : "探测执行未返回数据（" + r.status()
                            + (r.error() == null ? "" : "：" + r.error())
                            + "），将由分析智能体继续处理。\n";
            String title = probeSegmentTitle(ctx.answerContent.length() > 0);
            ctx.answerContent.append(title).append(segment);
            if (hasData) {
                // PR-1 UX（2026-11-30 拍板）: 有数据探测段即时下发 answer_partial（非终态事件），
                // 前端先渲染探测结果，Agent 结论由后续 done 整段替换 —— 内网慢模型场景用户提前有数据。
                // 发送失败不影响答案流（PR-2 同纪律）。
                try {
                    AiChatResult partial = AiChatResult.builder()
                            .code(200).eventType("answer_partial")
                            .ansUUID(ctx.ansUUID)
                            .conversationId(ctx.conversationId)
                            .formType(ctx.formType)
                            .agentId(ctx.agentId)
                            .agentName(ctx.agentName)
                            .lineResult(title + segment)
                            .resultAll(ctx.answerContent.toString())
                            .source(ctx.currentSource)
                            .build();
                    safeSendEvent(ctx.emitter, "answer_partial", partial);
                } catch (Exception e) {
                    log.warn("Probe answer_partial 发送失败 (不影响答案流): sessionId={}",
                            ctx.conversationId, e);
                }
            }
        }
    }

    private static String probeSegmentTitle(boolean needSeparator) {
        return (needSeparator ? "\n\n" : "") + "【探测结果】\n";
    }

    /** 证据束暂存（1A-6/1A-8）：AgentFallbackContext 八项输入 → ProbeEvidenceStore，轮末清理。 */
    private void stashProbeEvidence(StreamContext ctx, RouterDecision decision, String question,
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

    /**
     * 直连执行维度解析事件（调试用，/pm 智能体活动侧边栏首行展示）：
     * skill/scriptId + Layer1 提取体（含锚点原词，如 THIS_V/LAST:3V）+ 最终 params
     * （锚点已展开、.start/.end 已解析）+ resolved（activeKeys 全量解析值，含 skill
     * 未映射的动态键/后缀键）。缺参反问轮与执行轮都发。
     * 不带 toolCallId —— 避免被 tool_result_end 的按 id 合并策略吞掉该行。
     */
    private void sendDimensionExtractEvent(StreamContext ctx,
                                           DirectSkillExecutor.DirectExecutionPlan plan,
                                           DirectRouteSeam.Result routed) {
        try {
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("skill", plan.skillName());
            payload.put("scriptId", plan.scriptId());
            if (plan.needsAsk()) {
                payload.put("missingAsk", plan.missingAsk());
            }
            payload.put("extraction", plan.extraction());
            payload.put("params", plan.params());
            if (directSkillExecutor != null) {
                // 全量维度键解析值 (含 skill 未映射的动态键/后缀键), 调试对比提取是否正确
                payload.put("resolved", directSkillExecutor.resolvedValues(plan.extraction()));
            }
            java.util.Map<String, Object> routeInfo = routeDecisionPayload(routed);
            if (routeInfo != null) {
                payload.put("route", routeInfo);
            }
            AiChatResult event = AiChatResult.builder()
                    .code(0).eventType("dimension_extract")
                    .lineResult("🔍 维度解析：" + plan.skillName()
                            + (plan.needsAsk() ? "（缺参反问）" : ""))
                    .toolInput(EVENT_JSON.writerWithDefaultPrettyPrinter()
                            .writeValueAsString(payload))
                    .build();
            safeSendEvent(ctx.emitter, "dimension_extract", event);
        } catch (Exception e) {
            log.warn("dimension_extract 事件发送失败: sessionId={}", ctx.conversationId, e);
        }
    }

    /**
     * 路由判决摘要（路由诊断用）：verdict/code/coverage/reasons + F-2 阻断项 + 负向命中。
     * 仅 DirectRouteSeam 判决轮（routed.decision() 非空）携带；LEGACY_PLANS（flag OFF）不注入。
     */
    private static java.util.Map<String, Object> routeDecisionPayload(DirectRouteSeam.Result routed) {
        if (routed == null || routed.decision() == null || routed.verdict() == DirectRouteSeam.Verdict.LEGACY_PLANS) {
            return null;
        }
        RouterDecision decision = routed.decision();
        java.util.Map<String, Object> route = new java.util.LinkedHashMap<>();
        route.put("verdict", routed.verdict().name());
        route.put("code", decision.code() == null ? null : decision.code().name());
        route.put("coverage", decision.coverage() == null || decision.coverage().state() == null
                ? null : decision.coverage().state().name());
        route.put("reasons", decision.reasonCodes());
        route.put("origin", decision.origin() == null ? null : decision.origin().name());
        route.put("elapsedMs", decision.elapsedMs());
        // F-2 十项准入中非 PASS 项（阻断/不确定），诊断直执为何没走
        java.util.List<java.util.Map<String, Object>> f2Blocked = new java.util.ArrayList<>();
        for (RouterDecision.F2Item item : decision.f2Items()) {
            if (item.state() != TriState.PASS) {
                java.util.Map<String, Object> f2 = new java.util.LinkedHashMap<>();
                f2.put("name", item.name());
                f2.put("state", item.state() == null ? null : item.state().name());
                f2.put("basis", item.basis());
                f2Blocked.add(f2);
            }
        }
        if (!f2Blocked.isEmpty()) {
            route.put("f2Blocked", f2Blocked);
        }
        // 覆盖缺口明细 + 一句话人读归因（残留词等），前端徽标下直出
        java.util.List<CoverageGap> gaps = decision.coverage() == null
                ? java.util.List.of() : decision.coverage().gaps();
        if (gaps != null && !gaps.isEmpty()) {
            java.util.List<java.util.Map<String, Object>> gapList = new java.util.ArrayList<>();
            for (CoverageGap gap : gaps) {
                java.util.Map<String, Object> g = new java.util.LinkedHashMap<>();
                g.put("code", gap.code());
                g.put("detail", gap.detail());
                gapList.add(g);
            }
            route.put("gaps", gapList);
        }
        route.put("summary", humanRouteSummary(routed.verdict(), decision, gaps, f2Blocked));
        if (decision.negativeHits() != null && !decision.negativeHits().isEmpty()) {
            java.util.List<java.util.Map<String, Object>> negatives = new java.util.ArrayList<>();
            for (RouterDecision.NegativeHit hit : decision.negativeHits()) {
                java.util.Map<String, Object> neg = new java.util.LinkedHashMap<>();
                neg.put("nCode", hit.nCode());
                neg.put("reasonCode", hit.reasonCode());
                neg.put("detail", hit.detail());
                negatives.add(neg);
            }
            route.put("negatives", negatives);
        }
        return route;
    }

    /** 路由判决的一句话人读归因：DIRECT = 通过原因；PROBE/AGENT = 未走直执的具体缺口。 */
    private static String humanRouteSummary(DirectRouteSeam.Verdict verdict, RouterDecision decision,
                                            java.util.List<CoverageGap> gaps,
                                            java.util.List<java.util.Map<String, Object>> f2Blocked) {
        StringBuilder sb = new StringBuilder();
        if (decision.code() == RouteCode.DIRECT_FAST_PATH) {
            sb.append("判定直执：请求的指标与维度全部被识别消化");
        } else {
            sb.append("未走直执：");
            if (gaps != null && !gaps.isEmpty()) {
                java.util.List<String> parts = new java.util.ArrayList<>();
                for (CoverageGap gap : gaps) {
                    parts.add(gapHumanText(gap));
                }
                sb.append(String.join("；", parts));
            } else if (!f2Blocked.isEmpty()) {
                java.util.List<String> parts = new java.util.ArrayList<>();
                for (java.util.Map<String, Object> f2 : f2Blocked) {
                    Object name = f2.get("name");
                    Object basis = f2.get("basis");
                    parts.add(name + (basis == null ? "" : "（" + basis + "）"));
                }
                sb.append(String.join("；", parts));
            } else if (decision.reasonCodes() != null && !decision.reasonCodes().isEmpty()) {
                sb.append(String.join("；", decision.reasonCodes()));
            }
        }
        return sb.toString();
    }

    /** 缺口码 → 人读文本；UNCONSUMED_RESIDUAL 的 detail 直接带残留词原文。 */
    private static String gapHumanText(CoverageGap gap) {
        String detail = gap.detail() == null ? "" : gap.detail();
        switch (gap.code() == null ? "" : gap.code()) {
            case "UNCONSUMED_RESIDUAL": {
                String snippet = detail.contains(": ") && detail.startsWith("unconsumed residual")
                        ? detail.substring(detail.indexOf(": ") + 2) : detail;
                return "问题中有识别不了的残留文本「" + snippet + "」（不在任何维度/指标词表内）";
            }
            case "PLAN_COVERAGE_UNSUPPORTED":
                return "请求超出已命中技能的直接执行能力";
            case "COMPOUND_BRANCH_SHAPE_MISMATCH":
                return "复合请求的两个分支形态不一致";
            case "SIGNAL_OUT_OF_DIRECT_COVERAGE":
                return "指标不在直接执行覆盖域内：" + detail;
            case "MULTI_METRIC_PARTIAL_COVERAGE":
                return "多指标仅部分被技能覆盖：" + detail;
            case "DRILL_DOWN_UNEXPRESSED":
                return "下钻意图存在但未明确指出按什么下钻";
            case "ANAPHORA_RESOLUTION_FAILED":
                return "指代词无法解析：" + detail;
            case "CAPABILITY_UNDECLARED":
                return "请求要求的参数/能力技能未声明：" + detail;
            case "INVOCATION_PLAN_MISMATCH":
                return "指标与技能脚本不匹配：" + detail;
            default:
                return detail.isEmpty() ? "形态不确定" : detail;
        }
    }

    /**
     * 直接执行短路轮（docs/history/skill-direct-exec-plan.md §6）：boundedElastic 上直接调
     * script_exec 脚本并回发结果，不启 agent（零 token、不写 ResponseCache，与歧义反问轮同语义）。
     * 成功 → done(stdout，Markdown.vue 渲染表格/下载链接)；失败（非 0 退出/超时/拒绝）→
     * 直接报错，不回退 LLM（拍板口径）。cleanup 显式执行（同歧义短路轮的 complete-before-return 问题）。
     */
    private void runDirectExecution(StreamContext ctx, ResponseStrategy strategy,
                                    DirectSkillExecutor.DirectExecutionPlan plan, Runnable cleanup) {
        String toolCallId = UUID.randomUUID().toString();
        AtomicBoolean success = new AtomicBoolean(false);
        String inputJson;
        try {
            inputJson = EVENT_JSON.writeValueAsString(plan.params());
        } catch (Exception e) {
            inputJson = String.valueOf(plan.params());
        }
        try {
            ctx.hasSentExecuting.set(true);
            strategy.sendThink(ctx, ThinkPayload.progress(
                    "已匹配技能「" + plan.skillName() + "」，直接执行脚本 " + plan.scriptId() + "…"));

            // 与 LLM 路径 UX 一致：ActivityFeed 工具事件 + collector 记录（episodic/trace 有据）
            ctx.collector.recordByToolCallId(toolCallId, "script_exec", inputJson);
            AiChatResult start = AiChatResult.builder()
                    .code(0).eventType("tool_call_start")
                    .lineResult("🔧 调用工具：script_exec")
                    .toolCallId(toolCallId).toolCallName("script_exec")
                    .toolInput(inputJson)
                    .build();
            safeSendEvent(ctx.emitter, "tool_call_start", start);

            ScriptExecTool.ScriptExecution execution =
                    scriptExecTool.executeStructured(plan.scriptId(), plan.params());
            String stdout = ScriptExecOutputExtractor.extractStdout(execution.fullText());
            ctx.collector.updateOutputByToolCallId(toolCallId, stdout);
            AiChatResult end = AiChatResult.builder()
                    .code(0).eventType("tool_result_end")
                    .lineResult(execution.success() ? "✅ 完成：script_exec" : "❌ 失败：script_exec")
                    .toolCallId(toolCallId).toolCallName("script_exec")
                    .toolCallState(execution.success() ? "SUCCESS" : "ERROR")
                    .toolInput(inputJson)
                    .toolOutput(stdout)
                    .build();
            safeSendEvent(ctx.emitter, "tool_result_end", end);

            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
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
                strategy.sendError(ctx, new IllegalStateException("脚本 " + plan.scriptId()
                        + " 执行失败 (exit=" + execution.exitCode()
                        + ")，请核对脚本配置或联系管理员处理。"));
            }
        } catch (Exception e) {
            log.error("Direct skill execution failed: sessionId={} scriptId={}",
                    ctx.conversationId, plan.scriptId(), e);
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
            }
            try {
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
     * 多 skill 命中混合执行轮 (多skill命中全部直接执行方案.md §4.5, 拍板②③⑤):
     * boundedElastic 上按提及序串行执行 exec plan; 单脚本失败发 ERROR tool_result_end
     * + 报错文案继续下一个 (不中断、不回退 LLM); 反问文本并入完整答案 (拍板①方案B);
     * 每段 stdout 前插入空行+【short_summary】标题行、HTML 文档逐个包 ```html 围栏
     * (统一输出方案.md 方案A); recordResult 用 skill-aware 回填 (快照记最后一个执行的 skill)。
     * 终态事件整轮只发一次: 循环内逐段 sendText(…, true) 是 done/finish 终态事件, 会令
     * 前端提前 break 丢弃后续工具事件; 事件时序 N×(think+tool) → think done → 1×done(全文)。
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
                String toolCallId = UUID.randomUUID().toString();
                String inputJson;
                try {
                    inputJson = EVENT_JSON.writeValueAsString(plan.params());
                } catch (Exception e) {
                    inputJson = String.valueOf(plan.params());
                }
                try {
                    strategy.sendThink(ctx, ThinkPayload.progress(
                            "已匹配技能「" + plan.skillName() + "」，直接执行脚本 " + plan.scriptId() + "…"));

                    // 与 LLM 路径 UX 一致：ActivityFeed 工具事件 + collector 记录（episodic/trace 有据）
                    ctx.collector.recordByToolCallId(toolCallId, "script_exec", inputJson);
                    AiChatResult start = AiChatResult.builder()
                            .code(0).eventType("tool_call_start")
                            .lineResult("🔧 调用工具：script_exec")
                            .toolCallId(toolCallId).toolCallName("script_exec")
                            .toolInput(inputJson)
                            .build();
                    safeSendEvent(ctx.emitter, "tool_call_start", start);

                    ScriptExecTool.ScriptExecution execution =
                            scriptExecTool.executeStructured(plan.scriptId(), plan.params());
                    String stdout = ScriptExecOutputExtractor.extractStdout(execution.fullText());
                    ctx.collector.updateOutputByToolCallId(toolCallId, stdout);
                    AiChatResult end = AiChatResult.builder()
                            .code(0).eventType("tool_result_end")
                            .lineResult(execution.success() ? "✅ 完成：script_exec" : "❌ 失败：script_exec")
                            .toolCallId(toolCallId).toolCallName("script_exec")
                            .toolCallState(execution.success() ? "SUCCESS" : "ERROR")
                            .toolInput(inputJson)
                            .toolOutput(stdout)
                            .build();
                    safeSendEvent(ctx.emitter, "tool_result_end", end);

                    if (execution.success()) {
                        anySuccess = true;
                        // 快照回填 stdout 摘要 (拍板⑤): skill-aware, 只匹配最后执行的 skill
                        if (directSkillExecutor != null) {
                            directSkillExecutor.recordResult(ctx.userId, ctx.conversationId,
                                    plan.skillName(), stdout);
                        }
                        ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(fenceStdout(stdout));
                    } else {
                        // 拍板②: 单脚本失败不中断, ERROR tool_result_end 已发, 报错文案继续下一个
                        anyFailure = true;
                        String message = "脚本 " + plan.scriptId() + " 执行失败 (exit=" + execution.exitCode()
                                + ")，请核对脚本配置或联系管理员处理。";
                        ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(message).append('\n');
                    }
                } catch (Exception e) {
                    anyFailure = true;
                    log.error("Direct skill multi-execution failed: sessionId={} scriptId={}",
                            ctx.conversationId, plan.scriptId(), e);
                    String message = "脚本 " + plan.scriptId() + " 执行失败，请核对脚本配置或联系管理员处理。\n";
                    ctx.answerContent.append(multiSegmentTitle(plan, ctx.answerContent.length() > 0)).append(message);
                }
            }
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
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
            sb.append("\n```html\n").append(m.group()).append("\n```\n");
            last = m.end();
        }
        String tail = stdout.substring(last).strip();
        if (!tail.isEmpty()) {
            sb.append(tail);
        }
        return sb.toString();
    }

    // ── Event handling ──────────────────────────────────────────────────────

    /**
     * 处理单个流式事件（参考 v1 processChunk 模式）。
     *
     * <p>业务逻辑（与 v1 语义对齐，仅事件类型不同）：
     * <ul>
     *   <li>{@link AgentResultEvent} 是终止事件：提取最终文本，仅在 answerContent 为空时
     *       替换（避免"重复输出"bug — 流式 text_block_delta 已累积完整文本，再追加会双倍）</li>
     *   <li>{@link TextBlockDeltaEvent} 是流式 token：视为"思考"，累积到
     *       {@link StreamContext#thinkContent} 并通过 {@code sendThink}（action="执行中"）即时发送</li>
     *   <li>5 种 process 事件（agent_start, tool_call_start, tool_result_end,
     *       subagent_exposed, agent_end）转发到前端 ActivityFeed 做实时进度展示.
     *       tool_result_start 不转发 - 它无 payload, 与 tool_call_start/tool_result_end
     *       合并到同一行后无独立价值 (2026/07/26)</li>
     *   <li>其他事件（TextBlockStartEvent 等）直接跳过</li>
     * </ul>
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
            // Tag the current event's source (null for main agent, subagent name for
            // mirrored events) so the strategy can populate AiChatResult.source and
            // the frontend can route chunks to a subagent bubble instead of dumping
            // everything into the (empty) main reply bubble.
            ctx.currentSource = event.getSource();
            // AgentResultEvent 是终止事件：最终结果累积到 answerContent，不立即发送
            // The streaming text_block_delta events have already accumulated the full text
            // into thinkContent as it streamed in. Replacing answerContent with the
            // AgentResultEvent's final text would be fine, but we only do so if answerContent
            // is empty (i.e. no streaming happened — e.g. non-streaming model configs).
            // This avoids the "重复输出" bug where the full report appears twice.
            if (event instanceof AgentResultEvent) {
                String text = extractText(((AgentResultEvent) event).getResult());
                if (StringUtils.isNotBlank(text)) {
                    if (ctx.answerContent.length() == 0) {
                        ctx.answerContent.append(text);
                    } else {
                        // Probe 轮：探测段已先入 answerContent（非流式累积），此处追加 Agent 终文；
                        // 若跳过，done 整段替换会把 Agent 结论覆盖丢失（demo1-t1 实证：done 仅剩探测段）
                        ctx.answerContent.append("\n\n").append(text);
                    }
                }
                return;
            }

            // 从流式增量事件中提取文本 chunk
            String chunk = null;
            if (event instanceof TextBlockDeltaEvent delta) {
                chunk = delta.getDelta();
            } else if (event instanceof TextBlockStartEvent) {
                // New text block starts. The subagent (or main agent) emits a fresh
                // TextBlockStartEvent for each LLM generation - e.g. one per ReAct
                // reasoning step. Without a separator here, the deltas from block N+1
                // get appended directly to block N's tail in thinkContent, and the
                // frontend concatenates them as "blockN...blockN+1..." on one line.
                // That makes markdown syntax (### headings, | tables |, - lists)
                // start mid-line, where the parser can't detect them - they render
                // as literal text. Insert a "\n" separator so each block starts on
                // a fresh line; the parser then sees ^### / ^| / ^- properly.
                if (ctx.thinkContent.length() > 0) {
                    String sep = "\n";
                    ctx.thinkContent.append(sep);
                    ctx.hasSentExecuting.set(true);
                    strategy.sendThink(ctx, ThinkPayload.progress(sep));
                }
                return;
            }

            // 有 chunk 且非空 → 累积并发送"执行中"
            if (StringUtils.isNotBlank(chunk)) {
                ctx.thinkContent.append(chunk);
                ctx.hasSentExecuting.set(true);
                strategy.sendThink(ctx, ThinkPayload.progress(chunk));
                return;
            }

            // ── Process events (process-event-streaming.md) ─────────────────────
            // Forward 5 event types that carry no text but tell the user what the
            // agent is doing: agent_start, tool_call_start, tool_result_end,
            // subagent_exposed, agent_end. tool_result_start is intentionally NOT
            // forwarded - it carries no payload beyond toolCallId/name, and the
            // frontend now merges tool_call_start + tool_result_end into a single
            // row keyed by toolCallId (2026/07/26).
            // These are NOT accumulated into thinkContent/answerContent; they go out
            // as standalone SSE events with their own event name (matching
            // AgentEvent.getType()) so the frontend ActivityFeed can render a live
            // progress timeline. They use AiChatResult format (with eventType/toolCall*
            // fields) so the frontend chat.ts PROCESS_EVENTS matcher picks them up.
            String eventName = event.getType() != null ? event.getType().name().toLowerCase() : "custom";
            switch (eventName) {
                case "agent_start": {
                    if (!(event instanceof AgentStartEvent e)) return;
                    AiChatResult result = AiChatResult.builder()
                            .code(0).eventType(eventName)
                            .lineResult("🤖 启动智能体：" + e.getName() + " (" + e.getRole() + ")")
                            .agentNameRaw(e.getName()).agentRole(e.getRole())
                            .source(event.getSource())
                            .build();
                    safeSendEvent(ctx.emitter, eventName, result);
                    return;
                }
                case "tool_call_start": {
                    if (!(event instanceof ToolCallStartEvent e)) return;
                    ToolCallCollector.ToolCallDetail detail =
                            ctx.collector != null ? ctx.collector.getByToolCallId(e.getToolCallId()) : null;
                    AiChatResult result = AiChatResult.builder()
                            .code(0).eventType(eventName)
                            .lineResult("🔧 调用工具：" + e.getToolCallName())
                            .toolCallId(e.getToolCallId()).toolCallName(e.getToolCallName())
                            .toolInput(detail != null ? detail.input() : null)
                            .source(event.getSource())
                            .build();
                    safeSendEvent(ctx.emitter, eventName, result);
                    return;
                }
                case "tool_result_end": {
                    if (!(event instanceof ToolResultEndEvent e)) return;
                    String state = e.getState() != null ? e.getState().name() : "?";
                    ToolCallCollector.ToolCallDetail detail =
                            ctx.collector != null ? ctx.collector.getByToolCallId(e.getToolCallId()) : null;
                    AiChatResult result = AiChatResult.builder()
                            .code(0).eventType(eventName)
                            .lineResult("✅ 完成：" + e.getToolCallName() + " (" + state + ")")
                            .toolCallId(e.getToolCallId()).toolCallName(e.getToolCallName())
                            .toolCallState(state)
                            .toolInput(detail != null ? detail.input() : null)
                            .toolOutput(detail != null ? detail.output() : null)
                            .source(event.getSource())
                            .build();
                    safeSendEvent(ctx.emitter, eventName, result);
                    return;
                }
                case "subagent_exposed": {
                    if (!(event instanceof SubagentExposedEvent e)) return;
                    String label = e.getLabel() != null ? e.getLabel() : e.getSubagentId();
                    AiChatResult result = AiChatResult.builder()
                            .code(0).eventType(eventName)
                            .lineResult("👥 派单子智能体：" + label)
                            .subagentId(e.getSubagentId()).subagentLabel(e.getLabel())
                            .source(event.getSource())
                            .build();
                    safeSendEvent(ctx.emitter, eventName, result);
                    return;
                }
                case "agent_end": {
                    AiChatResult result = AiChatResult.builder()
                            .code(0).eventType(eventName)
                            .lineResult("✅ 智能体完成")
                            .source(event.getSource())
                            .build();
                    safeSendEvent(ctx.emitter, eventName, result);
                    return;
                }
                default:
                    // Other events (thinking_*, model_call_*, data_block_*, text_block_start/end,
                    // tool_call_delta, tool_result_*_delta, hint_block, etc.) are not forwarded.
                    return;
            }

        } catch (Exception e) {
            // 仅在确实发送过"执行中"时才补发"已执行"，保证成对
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析执行智能体"));
            }
            log.error("处理流式事件失败: sessionId={}", ctx.conversationId, e);
            throw new RuntimeException(e.getMessage(), e);
        }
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
        log.error("处理流式异常: sessionId={}", ctx.conversationId, error);
        clearProbeEvidence(ctx);
        // Trace 状态标记：标记 ERROR（RUNNING -> ERROR），在 cleanup 的 assemble 之前调用。
        try {
            if (ctx.traceCtx != null) {
                ctx.traceCtx.markError(error == null ? "unknown error" : error.getMessage());
            }
        } catch (Exception te) {
            log.warn("Trace markError failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
        }
        // Terminal event from the main agent (or system) - reset source so the
        // error event isn't tagged with the last subagent's name.
        ctx.currentSource = null;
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
                strategy.sendThink(ctx, ThinkPayload.done("分析执行智能体"));
            }
            strategy.sendError(ctx, error);
        } catch (Exception e) {
            log.warn("发送错误结果失败: sessionId={}", ctx.conversationId, e);
        } finally {
            // Plan B revision #7: explicit cleanup invocation. SseEmitter's onError
            // callback may not fire reliably (Spring 6.1.4 async dispatch issue).
            // Call cleanup explicitly here - it's CAS-guarded, so duplicate calls are no-ops.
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
        // Terminal event from the main agent - reset source so the final answer
        // isn't tagged with the last subagent's name (the answer is synthesized
        // by the main agent from subagent tool results, not the subagent itself).
        ctx.currentSource = null;
        try {
            // 仅在确实发送过"执行中"时才发送"已执行"，保证成对
            if (ctx.hasSentExecuting.get()) {
                strategy.sendThink(ctx, ThinkPayload.done("分析智能体"));
            }
            // 发送最终结果：一次性发完整 answerContent（不分片）。
            // 前端收到 done 事件后用完整文本替换流式累积内容，确保最终渲染正确。
            // 之前分5字符片段发送会导致前端只取最后一个片段覆盖，丢失大部分内容。
            String finalAnswer = ctx.answerContent.toString();
            if (StringUtils.isNotBlank(finalAnswer)) {
                strategy.sendText(ctx, TextPayload.chunk(finalAnswer, true));
            }
        } catch (Exception e) {
            log.warn("发送最终结果失败: sessionId={}", ctx.conversationId, e);
        } finally {
            // Trace 状态标记：标记 SUCCESS（RUNNING -> SUCCESS）。markSuccess 仅在 RUNNING 时生效，
            // 已为终态（ERROR/TIMEOUT）时不覆盖。在 cleanup 的 assemble 之前调用。
            try {
                if (ctx.traceCtx != null) {
                    ctx.traceCtx.markSuccess();
                }
            } catch (Exception te) {
                log.warn("Trace markSuccess failed for sessionId={}: {}", ctx.conversationId, te.getMessage());
            }
            // Same as error path: explicit cleanup in case onCompletion
            // doesn't fire (Spring 6.1.4 SseEmitter async dispatch issue).
            try {
                ctx.emitter.complete();
            } catch (Exception e) {
                log.warn("emitter.complete() 失败: sessionId={}", ctx.conversationId, e);
            }
        }
    }

    /**
     * 发送带 event name 的 SSE 事件。
     * Spring SseEmitter.event() 构造器会同时写入 {@code event:<name>} 和 {@code data:<json>}，
     * 前端 EventSource / fetch reader 可以通过 event name 区分不同类型的事件。
     */
    private void safeSendEvent(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            throw new RuntimeException(e.getMessage(), e);
        }
    }

    /**
     * 构造 cleanup 逻辑：取消订阅、清理 artifact、持久化 episodic 记忆、移除进行中调用标记。
     * 幂等执行（CAS 保证只执行一次）。
     */
    private Runnable buildCleanup(StreamContext ctx, String callKey, InFlightCall inFlight) {
        return () -> {
            // CAS 保证幂等：只执行一次
            if (!ctx.cleaned.compareAndSet(false, true)) return;
            // 1. 取消 Reactor 订阅，停止继续消耗 LLM token
            Disposable d = ctx.subscription.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
                log.info("v2 stream cancelled for sessionId={} (client disconnect/timeout)", ctx.conversationId);
            }
            // 1b. Trace 组装与投队列（在订阅取消后、artifact 清理前，确保采集完整）。
            // 状态标记已在 handleStreamSuccess/handleStreamError/onTimeout 中完成。
            try {
                if (ctx.traceCtx != null) {
                    AssembledTrace trace = traceAssembler.assemble(ctx.traceCtx);
                    traceQueue.offer(trace);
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
            // V3.0: 落盘验证事件流（verification_event 表，供回放/离线评估）
            try {
                verificationRecorder.recordEvents(ctx.verificationCtx);
            } catch (Exception ex) {
                log.warn("Verification event flush failed for sessionId={}: {}", ctx.conversationId, ex.getMessage());
            }
            // 3. 持久化 episodic 记忆：仅在存在工具调用上下文时记录
            try {
                String toolCallJson = ctx.collector.toJson();
                if (toolCallJson != null && !toolCallJson.isEmpty()) {
                    // 组装本次会话的消息列表：用户提问 + 助手回答（优先用最终结果，回退到思考内容）
                    List<Msg> sessionMessages = new ArrayList<>();
                    sessionMessages.add(ctx.userMsg);
                    String accumulatedText = ctx.answerContent.length() > 0
                            ? ctx.answerContent.toString()
                            : ctx.thinkContent.toString();
                    if (accumulatedText != null && !accumulatedText.isEmpty()) {
                        sessionMessages.add(Msg.builder().role(MsgRole.ASSISTANT)
                                .content(TextBlock.builder().text(accumulatedText).build())
                                .build());
                    }
                    // 异步持久化到 episodic 记忆系统，不阻塞 SSE 完成回调
                    episodicMemory.recordSessionWithToolContext(ctx.episodicSessionId, sessionMessages, toolCallJson)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe(
                                    null,
                                    ex -> log.warn("Episodic persist failed for sessionId={}: {}", ctx.episodicSessionId, ex.getMessage()),
                                    () -> log.debug("Episodic persist completed for sessionId={}", ctx.episodicSessionId));
                }
            } catch (Exception ex) {
                log.warn("Episodic persist setup failed for sessionId={}: {}", ctx.episodicSessionId, ex.getMessage());
            }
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
        String message = error.getMessage();
        if (message == null) {
            return "未知错误";
        }
        if (message.contains("Retries exhausted") || message.contains("Model request timeout after")) {
            return "请求已达最大重试次数，当前模型资源不足，请稍后再试。";
        }
        return message;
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
}