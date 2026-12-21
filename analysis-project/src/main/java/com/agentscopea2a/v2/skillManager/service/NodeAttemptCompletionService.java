package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.v2.skillManager.entity.FlowExecutionStatus;
import com.agentscopea2a.v2.skillManager.entity.FlowNodeAttemptStatus;
import com.agentscopea2a.v2.skillManager.entity.SkillFlowNodeAttempt;
import com.agentscopea2a.v2.skillManager.entity.FlowNodeExecutionStatus;
import com.agentscopea2a.v2.skillManager.entity.SkillFlowNodeExecution;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;

/** Applies a node result only while the originating attempt still owns the node lease. */
@Service
public class NodeAttemptCompletionService {

    private final SkillFlowMapper mapper;

    public NodeAttemptCompletionService(SkillFlowMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 同一事务保存节点正文及其尝试终态，取消已生效时二者同时记为取消。
     * @param node 本次执行的节点快照
     * @param attempt 认领时的尝试次数
     * @param leaseOwner 认领实例
     * @param resultJson 已校验的结果正文
     * @param completedAt 结束时间
     * @param audit 本次执行创建的审计记录
     * @return 是否仍有权提交结果，租约已转移时返回 false
     * @throws IllegalStateException 尝试记录未能同步更新时回滚本次提交
     */
    @Transactional("gaussCustomerTransactionManager")
    public boolean completeSuccess(SkillFlowNodeExecution node, int attempt, String leaseOwner,
                                   String resultJson, LocalDateTime completedAt, SkillFlowNodeAttempt audit) {
        node.setStatus(FlowNodeExecutionStatus.SUCCESS);
        node.setResultJson(resultJson);
        node.setErrorCode(null);
        node.setErrorMessage(null);
        node.setNextRunAt(null);
        node.setCompletedAt(completedAt);
        // 先校验归属，旧工作线程不能把已经失效的尝试记为成功。
        if (!complete(node, attempt, leaseOwner, completedAt)) return false;
        audit.setStatus(node.getStatus() == FlowNodeExecutionStatus.CANCELLED
                ? FlowNodeAttemptStatus.CANCELLED : FlowNodeAttemptStatus.SUCCESS);
        audit.setRetryable(false);
        audit.setCompletedAt(completedAt);
        audit.setDurationMs(Duration.between(audit.getStartedAt(), completedAt).toMillis());
        if (mapper.updateAttempt(audit) != 1) {
            throw new IllegalStateException("节点尝试状态已变化，无法提交结果，attemptId=" + audit.getId());
        }
        return true;
    }

    @Transactional("gaussCustomerTransactionManager")
    public boolean completeFailure(SkillFlowNodeExecution node, int attempt, String leaseOwner,
                                   boolean retryable, String errorCode, String errorMessage,
                                   LocalDateTime completedAt) {
        node.setErrorCode(errorCode);
        node.setErrorMessage(errorMessage);
        node.setStatus(retryable ? FlowNodeExecutionStatus.RETRY_WAIT : FlowNodeExecutionStatus.FAILED);
        node.setCompletedAt(retryable ? null : completedAt);
        return complete(node, attempt, leaseOwner, completedAt);
    }

    /**
     * 结束已失联且重试次数用尽的尝试，在同一事务内更新节点和尝试审计。
     *
     * @param node 调度扫描读到的节点快照
     * @param now 调度扫描时间
     * @return 本次成功结束节点时返回 true，状态已被其他执行者更新时返回 false
     */
    @Transactional("gaussCustomerTransactionManager")
    public boolean expireExhausted(SkillFlowNodeExecution node, LocalDateTime now) {
        node.setNextRunAt(null);
        if (!completeFailure(node, node.getAttemptCount(), node.getLeaseOwner(), false,
                "LEASE_EXPIRED", "Worker lease expired before completion", now)) {
            return false;
        }
        mapper.failRunningAttemptsForNode(node.getId(), now);
        return true;
    }

    private boolean complete(SkillFlowNodeExecution node, int attempt, String leaseOwner, LocalDateTime completedAt) {
        var execution = mapper.selectFlowExecutionForUpdate(node.getFlowExecutionId());
        if (execution == null) return false;
        if (execution.getStatus() == FlowExecutionStatus.CANCEL_REQUESTED ||
            execution.getStatus() == FlowExecutionStatus.CANCELLED) {
            node.setStatus(FlowNodeExecutionStatus.CANCELLED);
            node.setResultJson(null);
            node.setErrorCode(null);
            node.setErrorMessage(null);
            node.setNextRunAt(null);
            node.setCompletedAt(completedAt);
        }
        clearLease(node);
        return mapper.completeNodeAttempt(node, attempt, leaseOwner) == 1;
    }

    private static void clearLease(SkillFlowNodeExecution node) {
        node.setLeaseOwner(null);
        node.setLeaseExpiresAt(null);
    }
}
