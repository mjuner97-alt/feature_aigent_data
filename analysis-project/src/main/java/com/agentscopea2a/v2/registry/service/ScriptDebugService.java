package com.agentscopea2a.v2.registry.service;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.v2.hooks.ScriptExecOutputExtractor;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import com.agentscopea2a.v2.skillManager.service.ScriptParamRuleService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.Clock;
import java.time.LocalDate;
import com.agentscopea2a.v2.skillManager.config.SkillFlowProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Asynchronous, bounded debug runs for registered scripts. */
@Service
public class ScriptDebugService implements AutoCloseable {
    private final ScriptRegistryMapper mapper;
    private final ScriptParamValidator validator;
    private final ScriptInvoker invoker;
    private final ExecutorService executor;
    private final ScheduledExecutorService timeoutScheduler = Executors.newScheduledThreadPool(1);
    private final Map<String, RunState> runs = new ConcurrentHashMap<>();
    private final int maxConcurrent;
    private final ScriptParamRuleService paramRuleService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public ScriptDebugService(ScriptRegistryMapper mapper, ScriptParamValidator validator,
                              ScriptExecTool scriptExecTool,
                              @Value("${harness.a2a.script-debug.max-concurrent:2}") int maxConcurrent,
                              ScriptParamRuleService paramRuleService, ObjectMapper objectMapper,
                              @Qualifier("skillFlowClock") Clock clock) {
        this(mapper, validator, scriptExecTool::executeForDebug, maxConcurrent, paramRuleService, objectMapper, clock);
    }

    ScriptDebugService(ScriptRegistryMapper mapper, ScriptParamValidator validator,
                       ScriptInvoker invoker) {
        this(mapper, validator, invoker, 2);
    }

    ScriptDebugService(ScriptRegistryMapper mapper, ScriptParamValidator validator,
                       ScriptInvoker invoker, int maxConcurrent) {
        this(mapper, validator, invoker, maxConcurrent, null, new ObjectMapper(), Clock.system(SkillFlowProperties.ZONE_ID));
    }

    private ScriptDebugService(ScriptRegistryMapper mapper, ScriptParamValidator validator,
                               ScriptInvoker invoker, int maxConcurrent,
                               ScriptParamRuleService paramRuleService, ObjectMapper objectMapper, Clock clock) {
        this.mapper = mapper;
        this.validator = validator;
        this.invoker = invoker;
        this.maxConcurrent = maxConcurrent;
        this.paramRuleService = paramRuleService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.executor = Executors.newFixedThreadPool(maxConcurrent);
    }

    public DebugRun start(Long id, Map<String, Object> params, int requestedTimeoutSeconds) {
        return start(id, params, requestedTimeoutSeconds, null);
    }

    public DebugRun start(Long id, Map<String, Object> params, int requestedTimeoutSeconds, LocalDate dataDate) {
        ScriptRegistryEntry entry = mapper.selectById(id);
        if (entry == null) throw new IllegalArgumentException("SCRIPT_NOT_FOUND: 记录不存在");
        if (!Integer.valueOf(1).equals(entry.getEnabled())) throw new IllegalArgumentException("SCRIPT_DISABLED: 脚本未启用");
        LocalDate anchor = dataDate == null ? LocalDate.now(clock) : dataDate;
        Map<String, Object> resolvedParams = resolveParams(entry.getScriptId(), params, anchor);
        validator.validate(entry.getParamsSchema(), resolvedParams);
        int timeout = Math.max(1, Math.min(300, Math.min(requestedTimeoutSeconds <= 0 ? 60 : requestedTimeoutSeconds,
                entry.getTimeoutSeconds() == null ? 60 : entry.getTimeoutSeconds())));
        long active = runs.values().stream().filter(r -> !r.isTerminal()).count();
        if (active >= maxConcurrent) throw new IllegalStateException("DEBUG_CONCURRENCY_LIMIT: 当前调试任务已达上限");

        String runId = UUID.randomUUID().toString();
        RunState state = new RunState(runId, entry.getScriptId(), anchor.toString(), clock.getZone().getId());
        // Publish RUNNING before handing the state to another thread. The worker must never
        // write RUNNING after it may already have published a terminal result.
        state.status = "RUNNING";
        runs.put(runId, state);
        state.startedAt = System.currentTimeMillis();
        state.events.add(new DebugEvent("run_started", runId, "RUNNING", "", "", null, null, 0));
        Future<?> future = executor.submit(() -> execute(state, resolvedParams, timeout));
        state.future = future;
        state.timeoutFuture = timeoutScheduler.schedule(() -> timeout(state), timeout, TimeUnit.SECONDS);
        return state.snapshot();
    }

    private Map<String, Object> resolveParams(String scriptId, Map<String, Object> params, LocalDate dataDate) {
        if (paramRuleService == null) return params == null ? Map.of() : params;
        try {
            return paramRuleService.resolve(scriptId,
                    objectMapper.writeValueAsString(params == null ? Map.of() : params), dataDate);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("ScriptParamsInvalid: 参数无法序列化", e);
        }
    }

    private void timeout(RunState state) {
        if (state.isTerminal()) return;
        state.status = "TIMEOUT";
        state.exitCode = -1;
        state.elapsedMs = elapsed(state.startedAt);
        if (state.future != null) state.future.cancel(true);
        state.events.add(new DebugEvent("run_finished", state.runId, state.status, state.stdout,
                "调试任务超时", -1, state.status, state.elapsedMs));
    }

    private void execute(RunState state, Map<String, Object> params, int timeout) {
        long started = state.startedAt;
        try {
            String output = invoker.invoke(state.scriptId, params);
            if (state.isTerminal()) return;
            String stdout = output == null ? "" : output;
            state.stdout = stdout;
            // 与长任务一致，只有无执行头时才从错误提示识别启动失败。
            Integer exit = ScriptExecOutputExtractor.exitCode(stdout);
            if (exit != null && exit != 0) {
                state.status = stdout.contains("超时") ? "TIMEOUT" : "FAILED";
                state.exitCode = exit;
                state.stderr = stdout;
            } else if (exit == null && ScriptExecOutputExtractor.isLaunchFailure(stdout)) {
                state.status = "FAILED";
                state.exitCode = 1;
                state.stderr = stdout;
            } else {
                state.status = "SUCCESS";
                state.exitCode = 0;
            }
            state.events.add(new DebugEvent("stdout", state.runId, state.status, stdout, "", 0, null,
                    elapsed(started)));
        } catch (Exception e) {
            if (state.isTerminal()) return;
            state.status = "FAILED";
            state.exitCode = 1;
            state.stderr = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            state.events.add(new DebugEvent("stderr", state.runId, state.status, "", state.stderr, 1, null,
                    elapsed(started)));
        }
        state.elapsedMs = elapsed(started);
        if (state.timeoutFuture != null) state.timeoutFuture.cancel(false);
        state.events.add(new DebugEvent("run_finished", state.runId, state.status, state.stdout, state.stderr,
                state.exitCode, state.status, state.elapsedMs));
    }

    public DebugRun get(String runId) {
        RunState state = runs.get(runId);
        if (state == null) throw new IllegalArgumentException("DEBUG_RUN_NOT_FOUND: 任务不存在");
        return state.snapshot();
    }

    public List<DebugEvent> events(String runId) {
        RunState state = runs.get(runId);
        if (state == null) throw new IllegalArgumentException("DEBUG_RUN_NOT_FOUND: 任务不存在");
        return List.copyOf(state.events);
    }

    public boolean cancel(String runId) {
        RunState state = runs.get(runId);
        if (state == null) throw new IllegalArgumentException("DEBUG_RUN_NOT_FOUND: 任务不存在");
        if (state.isTerminal()) return false;
        state.status = "CANCELLED";
        if (state.future != null) state.future.cancel(true);
        state.elapsedMs = elapsed(state.startedAt);
        state.events.add(new DebugEvent("run_cancelled", state.runId, state.status, state.stdout, state.stderr,
                null, state.status, state.elapsedMs));
        return true;
    }

    private static long elapsed(long start) { return System.currentTimeMillis() - start; }

    @Override public void close() { executor.shutdownNow(); timeoutScheduler.shutdownNow(); }

    @FunctionalInterface
    interface ScriptInvoker { String invoke(String scriptId, Map<String, Object> params) throws Exception; }

    private static final class RunState {
        final String runId;
        final String scriptId;
        final String dataDate;
        final String timeZone;
        final List<DebugEvent> events = Collections.synchronizedList(new ArrayList<>());
        volatile String status = "QUEUED";
        volatile String stdout = "";
        volatile String stderr = "";
        volatile Integer exitCode;
        volatile Long elapsedMs;
        volatile long startedAt;
        volatile Future<?> future;
        volatile Future<?> timeoutFuture;
        RunState(String runId, String scriptId, String dataDate, String timeZone) {
            this.runId = runId; this.scriptId = scriptId; this.dataDate = dataDate; this.timeZone = timeZone;
        }
        boolean isTerminal() { return "SUCCESS".equals(status) || "FAILED".equals(status)
                || "TIMEOUT".equals(status) || "CANCELLED".equals(status); }
        DebugRun snapshot() { return new DebugRun(runId, scriptId, status, stdout, stderr, exitCode, elapsedMs, Instant.now().toString(), dataDate, timeZone); }
    }

    public record DebugRun(String runId, String scriptId, String status, String stdout, String stderr,
                           Integer exitCode, Long elapsedMs, String updatedAt, String dataDate, String timeZone) { }
    public record DebugEvent(String type, String runId, String status, String stdout, String stderr,
                             Integer exitCode, String terminalStatus, long elapsedMs) { }
}
